package dev.celldroid.filespkg

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DualPaneAndFtpTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var localRoot: File
    private lateinit var safDocs: FakeModuleDocuments
    private lateinit var ftpServer: SimulatedConsoleFtpServer
    private lateinit var ftpClient: FtpFileClient
    private lateinit var manager: DualPaneFileManager

    @Before
    fun setUp() {
        localRoot = tmp.newFolder("module_workspace")
        safDocs = FakeModuleDocuments(tmp.newFolder("saf_imports"))
        ftpServer = SimulatedConsoleFtpServer()
        ftpClient = FtpFileClient()
        manager = DualPaneFileManager(
            localRootDir = localRoot,
            documents = safDocs,
            ftpClient = ftpClient,
        )
    }

    @After
    fun tearDown() {
        if (::ftpServer.isInitialized) {
            ftpServer.close()
        }
    }

    private fun ftpConfig(
        host: String = "127.0.0.1",
        port: Int = ftpServer.port,
        user: String = "anonymous",
        pass: String = "celldroidkit@local",
    ) = FtpEndpointConfig(host = host, port = port, username = user, password = pass)

    @Test
    fun crossBackendTransfersVerifyCopyBeforeRemovingSourceOnMove() = runBlocking {
        // 1. Local -> USB/SAF (cópia de árvore com pasta e pacote)
        val srcFolder = File(localRoot, "project_alpha").apply { mkdirs() }
        val pkgBytes = syntheticPkgBytes(145_000, seed = 11)
        val metaBytes = "TITLE=Alpha\nVERSION=01.00\n".toByteArray(Charsets.UTF_8)
        File(srcFolder, "alpha_update.pkg").writeBytes(pkgBytes)
        File(srcFolder, "info.txt").writeBytes(metaBytes)

        val safRoot = safDocs.createRootTree("USB0")
        manager.refreshPane(PaneId.A)
        manager.setSafRoot(PaneId.B, safRoot, "USB0")

        manager.updateSelection(PaneId.A, setOf(srcFolder.canonicalPath))
        val copyLocalToSaf = manager.transferSelected(
            fromId = PaneId.A,
            toId = PaneId.B,
            move = false,
            overwriteConfirmed = false,
        )
        assertEquals(1, copyLocalToSaf.itemsProcessed)
        assertEquals(2, copyLocalToSaf.filesCopied)
        assertTrue("Origem deve existir após cópia", srcFolder.isDirectory)

        val safCopiedFolder = manager.paneB.entries.single { it.name == "project_alpha" && it.isDirectory }
        assertTrue(manager.enterDirectory(PaneId.B, safCopiedFolder.id))
        val safPkgEntry = manager.paneB.entries.single { it.name == "alpha_update.pkg" }
        assertArrayEquals(pkgBytes, safDocs.readRawBytes(safPkgEntry.id))

        // 2. USB/SAF -> FTP do Console (move = true: só remove SAF após validar bytes no FTP)
        manager.connectFtp(PaneId.A, ftpConfig(), initialDir = "/dev_hdd0/packages")
        manager.updateSelection(PaneId.B, setOf(safPkgEntry.id))
        val moveSafToFtp = manager.transferSelected(
            fromId = PaneId.B,
            toId = PaneId.A,
            move = true,
            overwriteConfirmed = false,
        )
        assertTrue(moveSafToFtp.moved)
        assertEquals(pkgBytes.size.toLong(), moveSafToFtp.bytesVerified)
        assertArrayEquals(pkgBytes, ftpServer.readFile("/dev_hdd0/packages/alpha_update.pkg"))
        assertTrue("Origem no SAF deve ter sido removida após verificação", manager.paneB.entries.none { it.name == "alpha_update.pkg" })

        // 3. FTP do Console -> Local (move = true)
        val localDestDir = File(localRoot, "from_ftp").apply { mkdirs() }
        manager.paneB.backend = PaneBackend.LOCAL
        manager.paneB.localDir = localDestDir
        manager.refreshPane(PaneId.B)

        val ftpPkgEntry = manager.paneA.entries.single { it.name == "alpha_update.pkg" }
        manager.updateSelection(PaneId.A, setOf(ftpPkgEntry.id))
        val moveFtpToLocal = manager.transferSelected(
            fromId = PaneId.A,
            toId = PaneId.B,
            move = true,
            overwriteConfirmed = false,
        )
        assertTrue(moveFtpToLocal.moved)
        val downloadedFile = File(localDestDir, "alpha_update.pkg")
        assertTrue(downloadedFile.isFile)
        assertArrayEquals(pkgBytes, downloadedFile.readBytes())
        assertFalse("Arquivo remoto deve ter sido removido após validar download", ftpServer.exists("/dev_hdd0/packages/alpha_update.pkg"))
    }

    @Test
    fun corruptedDestinationDuringMovePreservesOriginalSource() = runBlocking {
        val srcDir = File(localRoot, "src_safe").apply { mkdirs() }
        val dstDir = File(localRoot, "dst_corrupt").apply { mkdirs() }
        val original = syntheticPkgBytes(65_537, seed = 42)
        val sourceFile = File(srcDir, "precious.pkg").apply { writeBytes(original) }

        manager.paneA.localDir = srcDir
        manager.paneB.localDir = dstDir
        manager.refreshPane(PaneId.A)
        manager.refreshPane(PaneId.B)
        manager.updateSelection(PaneId.A, setOf(sourceFile.canonicalPath))

        manager.postWriteFaultInjector = { _, tempWritten ->
            // Corrompe 1 byte no arquivo temporário antes da revalidação SHA-256.
            if (tempWritten != null && tempWritten.isFile) {
                val tampered = tempWritten.readBytes()
                tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0xFF).toByte()
                tempWritten.writeBytes(tampered)
            }
        }

        try {
            manager.transferSelected(
                fromId = PaneId.A,
                toId = PaneId.B,
                move = true,
                overwriteConfirmed = false,
            )
            fail("Deveria falhar na verificação SHA-256 pós-escrita")
        } catch (expected: VfsException) {
            assertEquals(VfsErrorKind.COPY_VERIFY_FAILED, expected.kind)
        } finally {
            manager.postWriteFaultInjector = null
        }

        assertTrue("Arquivo de origem deve continuar intacto", sourceFile.isFile)
        assertArrayEquals(original, sourceFile.readBytes())
        assertFalse("Destino corrompido não deve ser promovido", File(dstDir, "precious.pkg").exists())
        assertTrue(
            "Nenhum temporário .cdk_part_ deve restar",
            dstDir.listFiles().orEmpty().none { it.name.startsWith(".cdk_part_") },
        )
    }

    @Test
    fun nameConflictRequiresConfirmationAndFtpOverwriteFailureRollsBackBackup() = runBlocking {
        val localSrc = File(localRoot, "conflict_src").apply { mkdirs() }
        val oldRemoteBytes = "VERSAO_ANTERIOR_ESTAVEL".toByteArray(Charsets.UTF_8)
        val newLocalBytes = syntheticPkgBytes(32_100, seed = 99)
        val candidate = File(localSrc, "patch.pkg").apply { writeBytes(newLocalBytes) }
        ftpServer.putFile("/dev_hdd0/packages/patch.pkg", oldRemoteBytes)

        manager.paneA.localDir = localSrc
        manager.refreshPane(PaneId.A)
        manager.connectFtp(PaneId.B, ftpConfig(), initialDir = "/dev_hdd0/packages")
        manager.updateSelection(PaneId.A, setOf(candidate.canonicalPath))

        // 1. Sem confirmação explícita: deve acusar NAME_CONFLICT sem tocar no arquivo existente.
        try {
            manager.transferSelected(PaneId.A, PaneId.B, move = false, overwriteConfirmed = false)
            fail("Esperava VfsErrorKind.NAME_CONFLICT")
        } catch (conflict: VfsException) {
            assertEquals(VfsErrorKind.NAME_CONFLICT, conflict.kind)
            assertEquals(listOf("patch.pkg"), conflict.conflicts)
        }
        assertArrayEquals(oldRemoteBytes, ftpServer.readFile("/dev_hdd0/packages/patch.pkg"))

        // 2. Com confirmação, mas simulando falha de promoção (RNTO) no servidor FTP: deve restaurar backup!
        ftpServer.failNextPromoteRntoToName = "patch.pkg"
        try {
            manager.transferSelected(PaneId.A, PaneId.B, move = true, overwriteConfirmed = true)
            fail("Esperava falha de promoção com rollback automático")
        } catch (_: VfsException) {
            // Esperado.
        }
        assertArrayEquals(
            "Backup verificável no FTP deve ter restaurado o conteúdo anterior",
            oldRemoteBytes,
            ftpServer.readFile("/dev_hdd0/packages/patch.pkg"),
        )
        assertTrue("Origem local deve ser preservada quando o upload falha", candidate.isFile)

        // 3. Nova tentativa confirmada sem falha injetada: substitui e limpa backup temporário.
        manager.transferSelected(PaneId.A, PaneId.B, move = false, overwriteConfirmed = true)
        assertArrayEquals(newLocalBytes, ftpServer.readFile("/dev_hdd0/packages/patch.pkg"))
        assertTrue(
            "Nenhum .cdk_bak_ ou .cdk_part_ deve permanecer no FTP",
            ftpServer.listRawNames("/dev_hdd0/packages").none {
                it.startsWith(".cdk_bak_") || it.startsWith(".cdk_part_")
            },
        )
    }

    @Test
    fun ftpResumeViaRestMlsdFallbackPasvBounceAndProtectedConsolePaths() = runBlocking {
        val fullPayload = syntheticPkgBytes(110_000, seed = 55)
        ftpServer.putFile("/dev_hdd0/packages/resumable.pkg", fullPayload)

        // Fallback automático de EPSV/MLSD desativados para PASV/LIST
        ftpServer.supportEpsv = false
        ftpServer.supportMlsd = false
        val listed = ftpClient.listDirectory(ftpConfig(), "/dev_hdd0/packages")
        assertEquals(listOf("resumable.pkg"), listed.map { it.name })

        // Raiz oculta partições críticas do Console (/dev_flash, /dev_blind) e bloqueia acesso direto
        val rootEntries = ftpClient.listDirectory(ftpConfig(), "/")
        assertTrue(rootEntries.none { it.name == "dev_flash" || it.name == "dev_blind" })
        for (protectedPath in listOf("/dev_flash", "/dev_blind/vsh", "/dev_hdd0/vsh/module")) {
            try {
                if (protectedPath.startsWith("/dev_hdd0/vsh")) {
                    ftpClient.createDirectory(ftpConfig(), "/dev_hdd0", "vsh")
                } else {
                    ftpClient.listDirectory(ftpConfig(), protectedPath)
                }
                fail("Caminho protegido deveria ser bloqueado: $protectedPath")
            } catch (e: FtpClientException) {
                assertEquals(FtpFailureKind.PROTECTED_PATH, e.kind)
            }
        }

        // Bloqueio de host público fora da LAN
        try {
            ftpClient.listDirectory(ftpConfig(host = "8.8.8.8"), "/dev_hdd0")
            fail("Host público fora da rede local deve ser rejeitado")
        } catch (e: FtpClientException) {
            assertEquals(FtpFailureKind.NON_LOCAL_HOST, e.kind)
        }

        // Proteção anti-bounce em PASV anunciando IP diferente do Console
        ftpServer.pasvAdvertisedIpOverride = "192.168.99.99"
        try {
            ftpClient.listDirectory(ftpConfig(), "/dev_hdd0/packages")
            fail("PASV com IP divergente deveria falhar")
        } catch (e: FtpClientException) {
            assertEquals(FtpFailureKind.PASV_HOST_MISMATCH, e.kind)
        } finally {
            ftpServer.pasvAdvertisedIpOverride = null
        }

        // Interrupção no meio do RETR e retomada exata com REST
        val partialFile = File(localRoot, "partial_download.pkg")
        ftpServer.retrCutAfterBytesOnce = 40_000
        try {
            ftpClient.downloadFileToStream(
                config = ftpConfig(),
                remotePath = "/dev_hdd0/packages/resumable.pkg",
                resumeOffset = 0L,
                openOutput = { FileOutputStream(partialFile, false) },
            )
            fail("Primeira tentativa deveria acusar transferência truncada")
        } catch (_: FtpClientException) {
            // Esperado após corte em 40.000 bytes.
        }
        assertEquals(40_000L, partialFile.length())

        val resumed = ftpClient.downloadFileToStream(
            config = ftpConfig(),
            remotePath = "/dev_hdd0/packages/resumable.pkg",
            resumeOffset = partialFile.length(),
            openOutput = { isResumed -> FileOutputStream(partialFile, isResumed) },
        )
        assertTrue(resumed.resumedFromOffset)
        assertEquals(70_000L, resumed.bytesTransferred)
        assertEquals(fullPayload.size.toLong(), resumed.totalRemoteBytes)
        assertArrayEquals(fullPayload, partialFile.readBytes())
    }

    @Test
    fun localConfinementSymlinkEscapeZipAuditSearchSortFavoritesAndSpaceCheck() = runBlocking {
        // Travessia fora da raiz local
        try {
            manager.resolveSafeLocal("../outside_secret.txt")
            fail("Travessia ../ deve falhar")
        } catch (e: VfsException) {
            assertEquals(VfsErrorKind.OUTSIDE_ROOT, e.kind)
        }

        // Symlink apontando para fora da raiz
        val outsideDir = tmp.newFolder("outside_target").apply {
            File(this, "secret.txt").writeText("top-secret")
        }
        val symlinkPath = localRoot.toPath().resolve("escape_link")
        val symlinkCreated = runCatching {
            Files.createSymbolicLink(symlinkPath, outsideDir.toPath())
            true
        }.getOrDefault(false)
        if (symlinkCreated) {
            manager.refreshPane(PaneId.A)
            assertTrue("Symlinks não devem aparecer na listagem", manager.paneA.entries.none { it.name == "escape_link" })
            try {
                manager.resolveSafeLocal(symlinkPath.toFile().path)
                fail("Symlink de escape deve ser bloqueado")
            } catch (e: VfsException) {
                assertEquals(VfsErrorKind.OUTSIDE_ROOT, e.kind)
            }
        }

        // Criação de pastas, ordenação, pesquisa, favoritos, renomeação e auditoria ZIP
        manager.createFolder(PaneId.A, "backups")
        val validZip = File(localRoot, "good.zip")
        ZipOutputStream(validZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("folder/readme.txt"))
            zos.write("conteudo".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val unsafeZip = File(localRoot, "zipslip.zip")
        ZipOutputStream(unsafeZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("../escape.bin"))
            zos.write(byteArrayOf(1, 2, 3))
            zos.closeEntry()
        }
        val pkgSmall = File(localRoot, "demo.pkg").apply { writeBytes(syntheticPkgBytes(2048, seed = 3)) }

        manager.refreshPane(PaneId.A)
        manager.setSortField(PaneId.A, FileSortField.SIZE)
        assertEquals("backups", manager.paneA.entries.first().name)

        manager.setSearchQuery(PaneId.A, "zip")
        assertEquals(setOf("good.zip", "zipslip.zip"), manager.visibleEntries(PaneId.A).map { it.name }.toSet())
        manager.setSearchQuery(PaneId.A, "")

        // Auditoria de propriedades: SHA-256 + ZIP seguro vs ZIP inseguro
        manager.updateSelection(PaneId.A, setOf(validZip.canonicalPath))
        val goodProps = manager.inspectSelection(PaneId.A)
        assertEquals(sha256HexOf(validZip.readBytes()), goodProps.sha256Hex)
        assertNotNull(goodProps.zipAudit)
        assertTrue(goodProps.zipAudit!!.isValid)
        assertEquals(1, goodProps.zipAudit!!.entryCount)

        manager.updateSelection(PaneId.A, setOf(unsafeZip.canonicalPath))
        val badProps = manager.inspectSelection(PaneId.A)
        assertNotNull(badProps.zipAudit)
        assertFalse("Zip-Slip deve ser reprovado na auditoria", badProps.zipAudit!!.isValid)

        // Favoritos + navegação + renomeação + exclusão
        val backupsEntry = manager.paneA.entries.single { it.name == "backups" }
        assertTrue(manager.enterDirectory(PaneId.A, backupsEntry.id))
        val fav = manager.buildFavoriteForCurrent(PaneId.A)
        assertNotNull(fav)
        manager.navigateRoot(PaneId.A)
        assertEquals("/", manager.currentLocationLabel(PaneId.A))
        manager.openFavorite(PaneId.A, fav!!)
        assertEquals("/backups", manager.currentLocationLabel(PaneId.A))
        manager.navigateUp(PaneId.A)

        manager.updateSelection(PaneId.A, setOf(pkgSmall.canonicalPath))
        assertEquals("demo_v2.pkg", manager.renameSelected(PaneId.A, "demo_v2.pkg"))
        val renamedEntry = manager.paneA.entries.single { it.name == "demo_v2.pkg" }

        // Falta de espaço livre no destino
        val lowSpaceManager = DualPaneFileManager(
            localRootDir = localRoot,
            documents = safDocs,
            ftpClient = ftpClient,
            freeSpaceProvider = { 100L },
        )
        lowSpaceManager.refreshPane(PaneId.A)
        lowSpaceManager.enterDirectory(PaneId.B, File(localRoot, "backups").canonicalPath)
        lowSpaceManager.updateSelection(PaneId.A, setOf(renamedEntry.id))
        try {
            lowSpaceManager.transferSelected(PaneId.A, PaneId.B, move = false, overwriteConfirmed = false)
            fail("Deveria recusar cópia quando espaço livre é insuficiente")
        } catch (e: VfsException) {
            assertEquals(VfsErrorKind.INSUFFICIENT_SPACE, e.kind)
        }

        // Exclusão
        manager.updateSelection(PaneId.A, setOf(unsafeZip.canonicalPath))
        assertEquals(1, manager.deleteSelected(PaneId.A))
        assertFalse(unsafeZip.exists())
    }
}

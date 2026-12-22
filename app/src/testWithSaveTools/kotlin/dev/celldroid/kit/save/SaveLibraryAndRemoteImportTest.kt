package dev.celldroid.kit.save

import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import dev.celldroid.kit.console.ConsoleConnectionManager
import dev.celldroid.kit.data.InMemoryPkgPreferencesStore
import dev.celldroid.kit.model.ConsoleProfile
import dev.celldroid.kit.net.ConsoleFtpClient
import dev.celldroid.kit.net.ConsoleFtpException
import dev.celldroid.kit.net.FtpErrorCode
import dev.celldroid.kit.net.FtpRestoreItem
import dev.celldroid.kit.net.FtpTargetConfig
import dev.celldroid.kit.net.FtpUploadItem
import dev.celldroid.kit.net.RemoteSaveCategory
import dev.celldroid.kit.net.RemoteSaveEntry
import dev.celldroid.kit.service.PkgTaskCoordinator
import dev.celldroid.kit.storage.SaveToolsSubdir
import dev.celldroid.kit.storage.StorageAccessManager
import dev.celldroid.kit.ui.screens.savetools.SaveLibraryFilter
import dev.celldroid.kit.ui.screens.savetools.SaveLibraryItemUi
import dev.celldroid.kit.ui.screens.savetools.SaveLibraryKeyStatus
import dev.celldroid.kit.ui.screens.savetools.SaveLibrarySort
import dev.celldroid.kit.ui.screens.savetools.SaveSubScreen
import dev.celldroid.kit.ui.screens.savetools.SaveToolsController
import dev.celldroid.kit.ui.screens.savetools.SaveToolsEvent
import dev.celldroid.kit.ui.screens.savetools.formatLibraryOwnerMaskOrNull
import dev.celldroid.save.PfdKeyMaterial
import dev.celldroid.save.SaveCancellationToken
import dev.celldroid.save.SaveErrorCode
import dev.celldroid.save.SaveKitException
import dev.celldroid.save.SavePathSafety
import dev.celldroid.save.SavePfdEngine
import dev.celldroid.save.SaveSfoDocument
import dev.celldroid.save.SaveZipBackupEngine
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.lang.reflect.Field
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder.BIG_ENDIAN
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SaveLibraryAndRemoteImportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val consoleRootFolderName = String(byteArrayOf(0x50, 0x53, 0x33), Charsets.US_ASCII)

    @Test
    fun allowlistStrictlyGatesActDatReadOnlyAndBlocksWritesAndTraversal() = runBlocking {
        assertEquals(65_536L, ConsoleFtpClient.DEFAULT_MAX_ACT_DAT_BYTES)

        // 1. Leitura exata permitida somente via READ_ACT_DAT dedicado sem habilitar xRegistry.sys.
        ConsoleFtpClient.enforceRemotePathAllowlist(
            normalizedPath = "/dev_hdd0/home/00000001/exdata/act.dat",
            mode = ConsoleFtpClient.FtpAccessMode.READ_ACT_DAT,
            allowXRegistryRead = false,
        )

        // 2. READ genérico em act.dat, escrita, restore, listagem de exdata, outros arquivos em exdata e xRegistry sem opt-in bloqueados.
        val deniedCases = listOf(
            Triple("/dev_hdd0/home/00000001/exdata/act.dat", ConsoleFtpClient.FtpAccessMode.READ, true),
            Triple("/dev_hdd0/home/00000001/exdata/act.dat", ConsoleFtpClient.FtpAccessMode.WRITE_UPLOAD, true),
            Triple("/dev_hdd0/home/00000001/exdata/act.dat", ConsoleFtpClient.FtpAccessMode.RESTORE_TARGET_DIR, true),
            Triple("/dev_hdd0/home/00000001/exdata", ConsoleFtpClient.FtpAccessMode.WRITE_UPLOAD, true),
            Triple("/dev_hdd0/home/00000001/exdata", ConsoleFtpClient.FtpAccessMode.READ, true),
            Triple("/dev_hdd0/home/00000001/exdata", ConsoleFtpClient.FtpAccessMode.READ_ACT_DAT, true),
            Triple("/dev_hdd0/home/00000001/exdata/ACT.DAT", ConsoleFtpClient.FtpAccessMode.READ, true),
            Triple("/dev_hdd0/home/00000001/exdata/ACT.DAT", ConsoleFtpClient.FtpAccessMode.READ_ACT_DAT, true),
            Triple("/dev_hdd0/home/00000001/EXDATA/act.dat", ConsoleFtpClient.FtpAccessMode.READ, true),
            Triple("/dev_hdd0/home/00000001/EXDATA/act.dat", ConsoleFtpClient.FtpAccessMode.READ_ACT_DAT, true),
            Triple("/dev_hdd0/home/00000001/exdata/other.bin", ConsoleFtpClient.FtpAccessMode.READ, true),
            Triple("/dev_hdd0/home/00000001/exdata/other.bin", ConsoleFtpClient.FtpAccessMode.READ_ACT_DAT, true),
            Triple(ConsoleFtpClient.XREGISTRY_REMOTE_PATH, ConsoleFtpClient.FtpAccessMode.READ, false),
            Triple(ConsoleFtpClient.XREGISTRY_REMOTE_PATH, ConsoleFtpClient.FtpAccessMode.READ_ACT_DAT, true),
            Triple(ConsoleFtpClient.XREGISTRY_REMOTE_PATH, ConsoleFtpClient.FtpAccessMode.WRITE_UPLOAD, true),
        )
        for ((path, mode, xregOptIn) in deniedCases) {
            try {
                ConsoleFtpClient.enforceRemotePathAllowlist(path, mode, allowXRegistryRead = xregOptIn)
                fail("Esperava ACCESS_DENIED_PATH para $path em modo $mode")
            } catch (err: ConsoleFtpException) {
                assertEquals("Falha em $path ($mode)", FtpErrorCode.ACCESS_DENIED_PATH, err.code)
            }
        }

        // 3. Travessia de caminho e caracteres de controle rejeitados imediatamente.
        val traversalCases = listOf(
            "/dev_hdd0/home/00000001/savedata/../exdata/act.dat",
            "/dev_hdd0/home/../00000001/exdata/act.dat",
            "/dev_hdd0/home/00000001\\exdata\\act.dat",
        )
        for (badPath in traversalCases) {
            try {
                ConsoleFtpClient.enforceRemotePathAllowlist(badPath, ConsoleFtpClient.FtpAccessMode.READ)
                fail("Esperava INVALID_REMOTE_PATH para $badPath")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.INVALID_REMOTE_PATH, err.code)
            }
        }

        val ftpClient = ConsoleFtpClient()
        FakeLoopbackFtpServer(
            existingDirs = mutableSetOf(
                "/dev_hdd0",
                "/dev_hdd0/home",
                "/dev_hdd0/home/00000001",
                "/dev_hdd0/home/00000001/exdata",
            ),
        ).use { server ->
            val cfg = FtpTargetConfig(host = "127.0.0.1", port = server.port)

            for (badUser in listOf("../00000001", "00000001/../../etc", "1234567", "0000000A", "..")) {
                try {
                    ftpClient.downloadUserActDat(cfg, badUser)
                    fail("userId8 inválido deveria ser rejeitado: $badUser")
                } catch (err: ConsoleFtpException) {
                    assertEquals(FtpErrorCode.INVALID_REMOTE_PATH, err.code)
                }
            }
            try {
                ftpClient.downloadUserActDat(cfg, "00000001\r\nQUIT")
                fail("CRLF em userId8 deveria lançar INVALID_INPUT")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.INVALID_INPUT, err.code)
            }
            try {
                ftpClient.downloadUserActDat(cfg, "00000001", maxBytes = 0L)
                fail("maxBytes <= 0 deveria lançar INVALID_INPUT")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.INVALID_INPUT, err.code)
            }
            try {
                ftpClient.downloadUserActDat(cfg, "00000001", maxBytes = ConsoleFtpClient.DEFAULT_MAX_ACT_DAT_BYTES + 1L)
                fail("maxBytes > 64 KiB deveria lançar TOO_LARGE")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.TOO_LARGE, err.code)
            }

            // Bloqueia upload e restore apontando para exdata sem tocar no socket remoto.
            try {
                ftpClient.uploadFiles(
                    config = cfg.copy(remoteDir = "/dev_hdd0/home/00000001/exdata", overwriteExisting = true),
                    files = listOf(FtpUploadItem("act.dat", 16L) { ByteArrayInputStream(ByteArray(16)) }),
                )
                fail("Upload em exdata deve ser bloqueado")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.ACCESS_DENIED_PATH, err.code)
            }
            try {
                ftpClient.restoreDirectoryStaged(
                    config = cfg,
                    remoteTargetDir = "/dev_hdd0/home/00000001/exdata",
                    files = listOf(FtpRestoreItem("act.dat", 16L) { ByteArrayInputStream(ByteArray(16)) }),
                )
                fail("Restore em exdata deve ser bloqueado")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.ACCESS_DENIED_PATH, err.code)
            }
            assertTrue("Nenhuma sessão FTP deve abrir para caminhos negados", server.commands.isEmpty())
        }
    }

    @Test
    fun directConsoleProfileAndActDatImportOverLoopbackHttpAndFtp() = runBlocking {
        val synthIdps1 = "0000000100850009"
        val synthIdps2 = "1020304050607A3F"
        val synthPsid1 = "A1B2C3D4E5F60718"
        val synthPsid2 = "293A4B5C6D7E8F90"
        val synthAcctUser1 = "112233445566ABCD"
        val synthAcctUser2 = "998877665544EF01"
        val synthActDat = ByteArray(4_152) { idx -> ((idx * 17 + 0x35) and 0xFF).toByte() }
        val oversizedActDat = ByteArray(70_000) { 0x42.toByte() }
        val xRegistryBlob = buildSyntheticXRegistrySys(
            mapOf(
                "00000001" to synthAcctUser1.lowercase(Locale.ROOT),
                "00000002" to synthAcctUser2.lowercase(Locale.ROOT),
            ),
        )

        val ftpDirs = mutableSetOf(
            "/dev_hdd0",
            "/dev_hdd0/home",
            "/dev_hdd0/home/00000001",
            "/dev_hdd0/home/00000001/exdata",
            "/dev_hdd0/home/00000002",
            // 00000002 propositalmente SEM pasta exdata (CWD retorna 550)
            "/dev_hdd0/home/00000003",
            "/dev_hdd0/home/00000003/exdata",
            "/dev_hdd0/home/00000004",
            "/dev_hdd0/home/00000004/exdata",
            "/dev_flash2",
            "/dev_flash2/etc",
        )

        val retrStartedLatch = CountDownLatch(1)
        val stallActDatForUser4 = AtomicBoolean(true)

        FakeLoopbackHttpServer(
            requireAdminUnlock = true,
            adminPwd = "adm123",
            idps1 = synthIdps1,
            idps2 = synthIdps2,
            psid1 = synthPsid1,
            psid2 = synthPsid2,
        ).use { httpServer ->
            FakeLoopbackFtpServer(
                existingDirs = ftpDirs,
                stallRetrPath = "/dev_hdd0/home/00000004/exdata/act.dat",
                shouldStallRetr = stallActDatForUser4::get,
                onRetrStalled = retrStartedLatch::countDown,
            ).use { ftpServer ->
                ftpServer.storedFiles["/dev_hdd0/home/00000001/localusername"] = "Alice\u0000\n".encodeToByteArray()
                ftpServer.storedFiles["/dev_hdd0/home/00000002/localusername"] = "Bruno\n".encodeToByteArray()
                ftpServer.storedFiles["/dev_hdd0/home/00000001/exdata/act.dat"] = synthActDat
                ftpServer.storedFiles["/dev_hdd0/home/00000003/exdata/act.dat"] = oversizedActDat
                ftpServer.storedFiles["/dev_hdd0/home/00000004/exdata/act.dat"] = ByteArray(128) { 0x11 }
                ftpServer.storedFiles[ConsoleFtpClient.XREGISTRY_REMOTE_PATH] = xRegistryBlob

                withHarness(ftpPortOverride = ftpServer.port) { harness ->
                    val controller = harness.controller
                    val vault = harness.vault

                    // Perfil manual de outro console deve ser integralmente preservado.
                    val manualOther = SavedConsoleProfile(
                        id = "manual-other-console",
                        label = "Sala Manual",
                        userId8 = "00000009",
                        accountIdHex16 = "CAFEBABE00001111",
                    )
                    vault.upsertProfile(manualOther, makeActive = true)

                    val console = ConsoleProfile(
                        id = "con-loopback-1",
                        name = "Console Rede",
                        host = "127.0.0.1",
                        port = httpServer.port,
                        adminPassword = "adm123",
                    )

                    // 1. Lista usuários remotos via FTP.
                    val usersResult = controller.fetchRemoteUsersForKeys(console)
                    assertTrue(usersResult.isSuccess)
                    val users = usersResult.getOrThrow()
                    assertEquals(listOf("00000001", "00000002", "00000003", "00000004"), users.map { it.userId8 })
                    assertEquals("Alice", users[0].localUsername)
                    assertEquals("Bruno", users[1].localUsername)
                    assertEquals("00000003", users[2].localUsername)

                    // 2. Importação de perfil único SEM xRegistry + act.dat presente (combinação em uma operação).
                    val singleRes = controller.importProfilesAndOptionalActDatFromPs3(
                        console = console,
                        selectedUsers = listOf(users[0]),
                        readXRegistryAccountId = false,
                        alsoImportActDatForUserId = "00000001",
                        setFirstActive = true,
                    ).getOrThrow()

                    assertEquals(1, singleRes.profilesImported)
                    assertTrue(singleRes.actDatImported)
                    assertFalse(singleRes.actDatMissing)
                    assertFalse(singleRes.actDatTooLarge)
                    assertArrayEquals(synthActDat, vault.loadActDat())

                    val expectedId1 = SaveToolsController.deterministicRemoteProfileId(console.id, "00000001")
                    assertEquals(expectedId1, vault.getActiveProfile()?.id)
                    val p1NoXreg = vault.getProfile(expectedId1)!!
                    assertEquals("Alice", p1NoXreg.label)
                    assertNull(p1NoXreg.accountIdHex16)
                    assertEquals(synthIdps1 + synthIdps2, p1NoXreg.idpsHex32)
                    assertEquals(synthPsid1 + synthPsid2, p1NoXreg.psidHex32)
                    assertNotNull("Perfil manual de outro console deve continuar salvo", vault.getProfile(manualOther.id))
                    assertTrue(
                        "Toda requisição HTTP deve enviar Connection: close",
                        httpServer.connectionHeaders.all { it.equals("close", ignoreCase = true) },
                    )
                    assertEquals("Modo Admin deve ser ativado on-demand apenas 1 vez", 1, httpServer.adminEnableHits.get())
                    assertTrue(ftpServer.commands.none { it.contains("xRegistry.sys") })

                    // 3. Importação de múltiplos perfis COM opt-in xRegistry.sys + act.dat ausente (550 em CWD exdata).
                    val multiRes = controller.importProfilesAndOptionalActDatFromPs3(
                        console = console,
                        selectedUsers = listOf(users[0], users[1], users[2]),
                        readXRegistryAccountId = true,
                        alsoImportActDatForUserId = "00000002",
                        setFirstActive = false,
                    ).getOrThrow()

                    assertEquals(3, multiRes.profilesImported)
                    assertFalse(multiRes.actDatImported)
                    assertTrue("Usuário sem exdata/act.dat deve sinalizar actDatMissing sem descartar perfis", multiRes.actDatMissing)
                    assertFalse(multiRes.actDatTooLarge)
                    assertEquals(
                        "xRegistry.sys deve ser lido apenas 1 vez para múltiplos usuários",
                        1,
                        ftpServer.commands.count { it == "RETR xRegistry.sys" },
                    )

                    val p1WithXreg = vault.getProfile(expectedId1)!!
                    val expectedId2 = SaveToolsController.deterministicRemoteProfileId(console.id, "00000002")
                    val expectedId3 = SaveToolsController.deterministicRemoteProfileId(console.id, "00000003")
                    val p2WithXreg = vault.getProfile(expectedId2)!!
                    val p3WithXreg = vault.getProfile(expectedId3)!!

                    assertEquals(synthAcctUser1, p1WithXreg.accountIdHex16)
                    assertEquals(synthAcctUser2, p2WithXreg.accountIdHex16)
                    assertNull(p3WithXreg.accountIdHex16)
                    assertEquals("Console Rede (00000003)", p3WithXreg.label)
                    assertNotNull(vault.getProfile(manualOther.id))

                    // 4. Importação combinada com act.dat acima de 64 KiB preserva perfis e marca actDatTooLarge.
                    val tooLargeCombined = controller.importProfilesAndOptionalActDatFromPs3(
                        console = console,
                        selectedUsers = listOf(users[2]),
                        readXRegistryAccountId = false,
                        alsoImportActDatForUserId = "00000003",
                        setFirstActive = false,
                    ).getOrThrow()
                    assertEquals(1, tooLargeCombined.profilesImported)
                    assertFalse(tooLargeCombined.actDatImported)
                    assertFalse(tooLargeCombined.actDatMissing)
                    assertTrue(tooLargeCombined.actDatTooLarge)

                    // 5. Importação isolada de act.dat: sucesso, 550 (sem pasta e sem arquivo), > 64 KiB (SIZE e stream) e travessia.
                    vault.removeActDat()
                    assertNull(vault.loadActDat())
                    val actOk = controller.importActDatFromPs3(console, "00000001")
                    assertEquals(synthActDat.size, actOk.getOrThrow())
                    assertArrayEquals(synthActDat, vault.loadActDat())

                    val actMissingDir = controller.importActDatFromPs3(console, "00000002")
                    val missingDirEx = actMissingDir.exceptionOrNull() as ConsoleFtpException
                    assertEquals(FtpErrorCode.SOURCE_UNAVAILABLE, missingDirEx.code)
                    assertEquals(550, missingDirEx.replyCode)

                    ftpServer.existingDirs += "/dev_hdd0/home/00000002/exdata"
                    val actMissingFile = controller.importActDatFromPs3(console, "00000002")
                    val missingFileEx = actMissingFile.exceptionOrNull() as ConsoleFtpException
                    assertEquals(FtpErrorCode.SOURCE_UNAVAILABLE, missingFileEx.code)
                    assertEquals(550, missingFileEx.replyCode)

                    val actTooBigBySize = controller.importActDatFromPs3(console, "00000003")
                    assertEquals(FtpErrorCode.TOO_LARGE, (actTooBigBySize.exceptionOrNull() as ConsoleFtpException).code)

                    ftpServer.disableSizeCommand.set(true)
                    val actTooBigByStream = controller.importActDatFromPs3(console, "00000003")
                    assertEquals(FtpErrorCode.TOO_LARGE, (actTooBigByStream.exceptionOrNull() as ConsoleFtpException).code)
                    ftpServer.disableSizeCommand.set(false)

                    val actTraversal = controller.importActDatFromPs3(console, "../00000001")
                    assertEquals(FtpErrorCode.INVALID_REMOTE_PATH, (actTraversal.exceptionOrNull() as ConsoleFtpException).code)

                    // 6. Cancelamento imediato durante download bloqueado de act.dat.
                    var sawCancel = false
                    val cancelJob = launch(Dispatchers.IO) {
                        try {
                            controller.importActDatFromPs3(console, "00000004")
                        } catch (ce: CancellationException) {
                            sawCancel = true
                            throw ce
                        }
                    }
                    assertTrue("Servidor FTP deveria alcançar RETR bloqueado", retrStartedLatch.await(3, TimeUnit.SECONDS))
                    cancelJob.cancel()
                    withTimeout(2_500L) {
                        cancelJob.join()
                    }
                    assertTrue("importActDatFromPs3 deve propagar CancellationException", sawCancel)

                    // Zero comandos de escrita enviados ao Console em toda a suíte!
                    assertTrue(
                        "Nenhum comando FTP de escrita pode ser enviado na importação",
                        ftpServer.commands.none { cmd ->
                            val v = cmd.substringBefore(' ').uppercase(Locale.ROOT)
                            v in setOf("STOR", "APPE", "DELE", "RNFR", "RNTO", "MKD", "RMD", "MFMT")
                        },
                    )
                }
            }
        }
    }

    @Test
    fun saveLibraryScannerDetectsRootsComputesKeyStatusRedactsSecretsAndHandlesControls() = runBlocking {
        val sfidBles = ByteArray(16) { (0x21 + it).toByte() }
        val sfidBljm = ByteArray(16) { (0x61 + it).toByte() }
        val missingKeyBcus = ByteArray(16) { (0x91 + it).toByte() }
        val fullCreateKeys = syntheticPfdKeys(
            mapOf(
                "BLES00111" to sfidBles,
                "BCUS98222" to missingKeyBcus,
                "BLJM60333" to sfidBljm,
            ),
        )

        val rawSecretAcct1 = "0011223344557a3f"
        val rawSecretAcct2 = "fedcba9876543210"
        val rawSecretPsid = ByteArray(16) { (0x41 + it).toByte() }

        val usbRoot = tmp.newFolder("usb_pendrive_root")
        val psDir = File(usbRoot, consoleRootFolderName).apply { mkdirs() }
        val savedataDir = File(psDir, "SAVEDATA").apply { mkdirs() }

        createSyntheticSaveInDir(
            parent = savedataDir,
            folderName = "BLES00111-SAVE01",
            title = "Zeta Racing",
            subTitle = "Championship",
            pfdVersion = 3,
            copyProtected = true,
            accountIdAscii = rawSecretAcct1,
            psid16 = rawSecretPsid,
            keys = fullCreateKeys,
            mtimeMs = 1_700_000_100_000L,
            includeIcon0 = true,
        )
        createSyntheticSaveInDir(
            parent = savedataDir,
            folderName = "BCUS98222-AUTO",
            title = "Alpha Quest",
            subTitle = "Prologue",
            pfdVersion = 4,
            copyProtected = false,
            accountIdAscii = rawSecretAcct2,
            psid16 = rawSecretPsid,
            keys = fullCreateKeys,
            mtimeMs = 1_700_000_500_000L,
            includeIcon0 = true,
        )
        createSyntheticSaveInDir(
            parent = savedataDir,
            folderName = "BLJM60333-SLOT1",
            title = "Mecha Chronicle",
            subTitle = "Episode 3",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = null,
            psid16 = null,
            keys = fullCreateKeys,
            mtimeMs = 1_700_000_300_000L,
            includeIcon0 = false,
        )
        createSyntheticSaveInDir(
            parent = savedataDir,
            folderName = "NPHB00444-PLAIN",
            title = "Delta Puzzle",
            subTitle = "Stage 9",
            pfdVersion = null,
            copyProtected = true,
            accountIdAscii = null,
            psid16 = null,
            keys = null,
            mtimeMs = 1_700_000_200_000L,
            includeIcon0 = true,
        )
        createSyntheticSaveInDir(
            parent = savedataDir,
            folderName = "BLKS20555-FREE",
            title = "Beta Sandbox",
            subTitle = "Creative",
            pfdVersion = null,
            copyProtected = false,
            accountIdAscii = null,
            psid16 = null,
            keys = null,
            mtimeMs = 1_700_000_400_000L,
            includeIcon0 = false,
        )
        fullCreateKeys.clear()

        val fakeBitmap = allocateTestBitmapOrNull()
        val decodedIconSizes = Collections.synchronizedList(mutableListOf<Int>())

        withHarness(
            thumbnailDecoder = { bytes, maxPx ->
                decodedIconSizes += maxPx + bytes.size * 0
                fakeBitmap
            },
        ) { harness ->
            val controller = harness.controller
            val vault = harness.vault

            // 1. Auto-detecção ao apontar para a raiz do pendrive, para PS3/ e para PS3/SAVEDATA/.
            controller.openLocalSaveFolder(usbRoot)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            assertEquals(5, controller.session.value.library.items.size)
            assertNull("openLocalSaveFolder na raiz da coleção deve abrir biblioteca, não save único", controller.session.value.openSave)
            assertEquals("dir:${usbRoot.absolutePath}", harness.store.preferences.value.lastSaveLibraryUriOrPath)

            controller.openLocalSaveFolder(psDir)
            awaitCondition { !controller.session.value.library.isScanning && controller.session.value.library.localRootDir == psDir }
            assertEquals(5, controller.session.value.library.items.size)

            controller.openSaveLibraryFolder(savedataDir)
            awaitCondition { !controller.session.value.library.isScanning && controller.session.value.library.localRootDir == savedataDir }
            assertEquals("dir:${savedataDir.absolutePath}", harness.store.preferences.value.lastSaveLibraryUriOrPath)

            // 2. Sem games.conf: 3 saves PFD ficam MISSING_KEY e 2 sem PFD ficam UNPROTECTED.
            val summaryBeforeKeys = controller.session.value.library.summary
            assertEquals(5, summaryBeforeKeys.totalSaves)
            assertEquals(0, summaryBeforeKeys.keyAvailableCount)
            assertEquals(3, summaryBeforeKeys.missingKeyCount)
            assertEquals(2, summaryBeforeKeys.unprotectedCount)
            assertEquals(3, summaryBeforeKeys.copyProtectedCount)
            assertEquals(2, summaryBeforeKeys.accountBoundCount)

            // 3. Importar games.conf no cofre recalcula automaticamente keyStatus e resumo via statusFlow!
            val gamesConfText = buildString {
                appendLine("[BLES00111]")
                append("secure_file_id").append(":* = ").appendLine(toHex(sfidBles))
                appendLine("[BLJM60333]")
                append("secure_file_id").append(":* = ").appendLine(toHex(sfidBljm))
            }
            vault.importGamesConf(gamesConfText)
            awaitCondition { controller.session.value.library.summary.keyAvailableCount == 2 }

            val libAfterKeys = controller.session.value.library
            assertEquals(2, libAfterKeys.summary.keyAvailableCount)
            assertEquals(1, libAfterKeys.summary.missingKeyCount)
            assertEquals(2, libAfterKeys.summary.unprotectedCount)

            val byFolder = libAfterKeys.items.associateBy { it.folderName }
            val itemBles = byFolder.getValue("BLES00111-SAVE01")
            val itemBcus = byFolder.getValue("BCUS98222-AUTO")
            val itemBljm = byFolder.getValue("BLJM60333-SLOT1")
            val itemNphb = byFolder.getValue("NPHB00444-PLAIN")
            val itemBlks = byFolder.getValue("BLKS20555-FREE")

            assertEquals(SaveLibraryKeyStatus.KEY_AVAILABLE, itemBles.keyStatus)
            assertEquals(3, itemBles.pfdVersion)
            assertEquals("BLES00111", itemBles.titleId)
            assertEquals("EU", itemBles.regionCode)
            assertEquals("•••• 7A3F", itemBles.maskedAccountId)
            assertEquals("•••• 0001", itemBles.maskedUserId)

            assertEquals(SaveLibraryKeyStatus.MISSING_KEY, itemBcus.keyStatus)
            assertEquals(4, itemBcus.pfdVersion)
            assertEquals("BCUS98222", itemBcus.titleId)
            assertEquals("US", itemBcus.regionCode)

            assertEquals(SaveLibraryKeyStatus.KEY_AVAILABLE, itemBljm.keyStatus)
            assertEquals("JP", itemBljm.regionCode)
            assertFalse(itemBljm.isAccountBound)

            assertEquals(SaveLibraryKeyStatus.UNPROTECTED, itemNphb.keyStatus)
            assertEquals("AS", itemNphb.regionCode)
            assertNull(itemNphb.pfdVersion)

            assertEquals(SaveLibraryKeyStatus.UNPROTECTED, itemBlks.keyStatus)
            assertEquals("KR", itemBlks.regionCode)

            // 4. Zero vazamento de segredos em toString() ou campos do modelo.
            val forbiddenHexFragments = listOf(
                rawSecretAcct1.substring(0, 12),
                rawSecretAcct2.substring(0, 12),
                toHex(rawSecretPsid).substring(0, 12),
                toHex(sfidBles).substring(0, 12),
                toHex(sfidBljm).substring(0, 12),
            )
            val dumps = libAfterKeys.items.map { it.toString() } +
                listOf(libAfterKeys.toString(), controller.session.value.toString())
            for (dump in dumps) {
                assertTrue(dump.contains("secrets=[REDACTED]"))
                for (secretFrag in forbiddenHexFragments) {
                    assertFalse("Vazamento detectado em toString(): $secretFrag", dump.contains(secretFrag, ignoreCase = true))
                }
            }
            val modelFieldNames = SaveLibraryItemUi::class.java.declaredFields.map(Field::getName)
            assertFalse(modelFieldNames.any { it.contains("Hex", ignoreCase = true) || it == "accountId" || it == "psid" })

            // 5. Busca, filtros rápidos e ordenação.
            controller.setLibrarySort(SaveLibrarySort.TITLE)
            assertEquals(
                listOf("Alpha Quest", "Beta Sandbox", "Delta Puzzle", "Mecha Chronicle", "Zeta Racing"),
                controller.session.value.library.visibleItems().map { it.title },
            )

            controller.setLibrarySort(SaveLibrarySort.TITLE_ID)
            assertEquals(
                listOf("BCUS98222", "BLES00111", "BLJM60333", "BLKS20555", "NPHB00444"),
                controller.session.value.library.visibleItems().map { it.titleId },
            )

            controller.setLibrarySort(SaveLibrarySort.LAST_MODIFIED)
            assertEquals(
                listOf("BCUS98222-AUTO", "BLKS20555-FREE", "BLJM60333-SLOT1", "NPHB00444-PLAIN", "BLES00111-SAVE01"),
                controller.session.value.library.visibleItems().map { it.folderName },
            )

            controller.setLibraryFilter(SaveLibraryFilter.KEY_AVAILABLE)
            assertEquals(2, controller.session.value.library.visibleItems().size)
            controller.setLibraryFilter(SaveLibraryFilter.MISSING_KEY)
            assertEquals(listOf("BCUS98222-AUTO"), controller.session.value.library.visibleItems().map { it.folderName })
            controller.setLibraryFilter(SaveLibraryFilter.UNPROTECTED)
            assertEquals(2, controller.session.value.library.visibleItems().size)
            controller.setLibraryFilter(SaveLibraryFilter.COPY_PROTECTED)
            assertEquals(3, controller.session.value.library.visibleItems().size)
            controller.setLibraryFilter(SaveLibraryFilter.ACCOUNT_BOUND)
            assertEquals(2, controller.session.value.library.visibleItems().size)

            controller.setLibraryFilter(SaveLibraryFilter.ALL)
            controller.setLibrarySearchQuery("mecha")
            assertEquals(listOf("BLJM60333-SLOT1"), controller.session.value.library.visibleItems().map { it.folderName })

            // 6. Seleção visível + abrir item + closeSave() preservando integralmente o estado da biblioteca!
            controller.selectVisibleLibraryItems()
            assertEquals(setOf(itemBljm.id), controller.session.value.library.selectedIds)
            controller.openLibrarySave(itemBles)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }
            assertEquals("Zeta Racing", controller.session.value.openSave?.displayName)

            controller.closeSave()
            assertNull(controller.session.value.openSave)
            val preservedLib = controller.session.value.library
            assertEquals(5, preservedLib.items.size)
            assertEquals("mecha", preservedLib.searchQuery)
            assertEquals(SaveLibrarySort.LAST_MODIFIED, preservedLib.sort)
            assertEquals(setOf(itemBljm.id), preservedLib.selectedIds)

            // 7. Miniatura sob demanda: inSampleSize <= 192px e limite LRU de 48 itens.
            assertEquals(2, SaveToolsController.computeThumbnailSampleSize(320, 176, 192))
            assertEquals(16, SaveToolsController.computeThumbnailSampleSize(1920, 1080, 192))
            assertEquals(0, decodedIconSizes.size) // Zero decodificação durante o scan!
            if (fakeBitmap != null) {
                for (idx in 1..55) {
                    val synthItem = itemBles.copy(id = "lru-$idx", modifiedEpochMs = idx.toLong())
                    assertNotNull(controller.loadLibraryThumbnail(synthItem))
                }
                assertEquals(55, decodedIconSizes.size)
                // Os últimos 48 (8..55) permanecem em cache (sem nova decodificação); o item #1 foi evictado.
                controller.loadLibraryThumbnail(itemBles.copy(id = "lru-55", modifiedEpochMs = 55L))
                assertEquals(55, decodedIconSizes.size)
                controller.loadLibraryThumbnail(itemBles.copy(id = "lru-1", modifiedEpochMs = 1L))
                assertEquals(56, decodedIconSizes.size)
            }

            // 8. Rejeita symlink dentro de SAVEDATA durante nova varredura.
            val outsideTarget = tmp.newFolder("outside_symlink_target")
            File(outsideTarget, "PARAM.SFO").writeBytes(buildSyntheticSfoBytes("EVIL00001", "Evil"))
            val symlinkChild = File(savedataDir, "EVIL00001-LINK")
            val createdLink = runCatching {
                Files.createSymbolicLink(symlinkChild.toPath(), outsideTarget.toPath())
                true
            }.getOrDefault(false)
            if (createdLink) {
                controller.clearSaveLibrary()
                awaitCondition { harness.store.preferences.value.lastSaveLibraryUriOrPath == null }
                controller.openSaveLibraryFolder(savedataDir)
                awaitCondition { !controller.session.value.library.isScanning }
                assertFalse("Pasta contendo symlink não deve carregar biblioteca insegura", controller.session.value.library.isLoaded)
                Files.deleteIfExists(symlinkChild.toPath())
            }
        }
    }

    @Test
    fun safSaveLibraryAvoidsFullStagingOnScanSupportsCancelAndExecutesAllFourBatchActions() = runBlocking {
        val sfid1 = ByteArray(16) { (0x31 + it).toByte() }
        val sfid2 = ByteArray(16) { (0x71 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(
            mapOf(
                "BLES00701" to sfid1,
                "BLUS30702" to sfid2,
            ),
        )

        val safUsbBackingRoot = tmp.newFolder("saf_usb_backing")
        val safPsDir = File(safUsbBackingRoot, consoleRootFolderName).apply { mkdirs() }
        val safSaveDataDir = File(safPsDir, "SAVEDATA").apply { mkdirs() }

        createSyntheticSaveInDir(
            parent = safSaveDataDir,
            folderName = "BLES00701-SAVE",
            title = "Saf Adventure One",
            subTitle = "Slot A",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1111222233334444",
            psid16 = ByteArray(16) { 0x12 },
            keys = pfdKeys,
            mtimeMs = 1_700_100_000_000L,
            includeIcon0 = true,
        )
        createSyntheticSaveInDir(
            parent = safSaveDataDir,
            folderName = "BLUS30702-SAVE",
            title = "Saf Adventure Two",
            subTitle = "Slot B",
            pfdVersion = 3,
            copyProtected = true,
            accountIdAscii = "5555666677778888",
            psid16 = ByteArray(16) { 0x34 },
            keys = pfdKeys,
            mtimeMs = 1_700_200_000_000L,
            includeIcon0 = true,
        )
        createSyntheticSaveInDir(
            parent = safSaveDataDir,
            folderName = "NPUB30703-PLAIN",
            title = "Saf Plain Save",
            subTitle = "Unprotected",
            pfdVersion = null,
            copyProtected = true,
            accountIdAscii = "9999aaaabbbbcccc",
            psid16 = ByteArray(16) { 0x56 },
            keys = null,
            mtimeMs = 1_700_300_000_000L,
            includeIcon0 = false,
        )

        val safReadNames = Collections.synchronizedList(mutableListOf<String>())
        val slowScanDelayMs = AtomicInteger(0)
        val safKey = "content://usb.simulated/tree/root"

        withHarness(
            safRootMap = mapOf(safKey to safUsbBackingRoot),
            onSafInputOpened = { doc ->
                val delayNow = slowScanDelayMs.get()
                if (delayNow > 0) {
                    Thread.sleep(delayNow.toLong())
                }
                safReadNames += (doc.name ?: "?")
            },
        ) { harness ->
            val controller = harness.controller
            val vault = harness.vault

            populateVaultWithSyntheticPfdKeys(vault, pfdKeys)
            val targetOwner = SavedConsoleProfile(
                id = "target-owner",
                label = "Novo Dono",
                userId8 = "00000007",
                accountIdHex16 = "AABBCCDDEEFF9876",
                psidHex32 = "77".repeat(16),
                idpsHex32 = "88".repeat(16),
            )
            vault.upsertProfile(targetOwner, makeActive = true)

            // 1. Teste de cancelamento limpo durante varredura lenta via clearSaveLibrary().
            slowScanDelayMs.set(120)
            controller.openSaveLibrarySafKeyForTest(safKey)
            delay(30)
            controller.clearSaveLibrary()
            slowScanDelayMs.set(0)
            assertFalse(controller.session.value.library.isLoaded)
            safReadNames.clear()

            // 2. Varredura rápida na raiz SAF: lê APENAS PARAM.SFO e PARAM.PFD (zero payloads e zero staging!).
            controller.openSaveLibrarySafKeyForTest(safKey)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }

            assertEquals("saf:$safKey", harness.store.preferences.value.lastSaveLibraryUriOrPath)
            assertEquals(3, controller.session.value.library.items.size)
            assertTrue(
                "Durante o scan SAF nenhum SAVEDATA.DAT ou ICON0.PNG pode ser lido: lidos=$safReadNames",
                safReadNames.all { it == "PARAM.SFO" || it == "PARAM.PFD" },
            )
            val safOpenCache = File(harness.cacheDir, "savetools/saf_open")
            assertTrue(
                "Nenhum diretório de staging deve ser criado durante a varredura SAF",
                !safOpenCache.exists() || safOpenCache.listFiles().orEmpty().isEmpty(),
            )

            // 3. openLibrarySave copia para staging SOMENTE o save clicado.
            safReadNames.clear()
            val itemOne = controller.session.value.library.items.first { it.folderName == "BLES00701-SAVE" }
            controller.openLibrarySave(itemOne)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }
            assertEquals("Saf Adventure One", controller.session.value.openSave?.displayName)
            assertEquals(1, safOpenCache.listFiles().orEmpty().size)
            controller.closeSave()
            assertNull(controller.session.value.openSave)

            // 4. Seleciona apenas BLES00701-SAVE e NPUB30703-PLAIN (deixando BLUS30702-SAVE desmarcado e intocado).
            val itemPlain = controller.session.value.library.items.first { it.folderName == "NPUB30703-PLAIN" }
            val unselectedBeforeBytes = File(safSaveDataDir, "BLUS30702-SAVE/PARAM.SFO").readBytes()
            controller.clearLibrarySelection()
            controller.toggleLibrarySelection(itemOne.id, itemOne.sourceRootKey, itemOne.scanGeneration)
            controller.toggleLibrarySelection(itemPlain.id, itemPlain.sourceRootKey, itemPlain.scanGeneration)
            assertEquals(2, controller.session.value.library.selectedIds.size)

            // Ação em lote #3: Verificar PFD em lote (1 PFD válido + 1 desprotegido pulado).
            controller.batchVerifyPfdSelectedLibrarySaves()
            awaitCondition { !controller.session.value.isBusy && controller.session.value.library.lastBatchVerifyResult != null }
            val verifyRes = controller.session.value.library.lastBatchVerifyResult!!
            assertEquals(1, verifyRes.verifiedOkCount)
            assertEquals(0, verifyRes.failedCount)
            assertEquals(1, verifyRes.skippedNoPfdCount)

            // Ação em lote #2: Remover trava Copy-Protected em lote (via confirmação obrigatória + auto-backup).
            controller.batchUnlockCopyLockSelectedLibrarySaves()
            assertNotNull("Sobrescrita em lote deve solicitar confirmação", controller.session.value.pendingConfirmation)
            controller.confirmPendingOverwrite()
            awaitCondition { !controller.session.value.isBusy && !controller.session.value.library.isScanning }

            val unlockedSfo1 = SaveSfoDocument.parse(File(safSaveDataDir, "BLES00701-SAVE/PARAM.SFO").readBytes())
            val unlockedSfoPlain = SaveSfoDocument.parse(File(safSaveDataDir, "NPUB30703-PLAIN/PARAM.SFO").readBytes())
            assertFalse(unlockedSfo1.isCopyProtected)
            assertFalse(unlockedSfoPlain.isCopyProtected)
            assertTrue(SavePfdEngine.verifyDirectory(File(safSaveDataDir, "BLES00701-SAVE"), pfdKeys).isValid)

            // Ação em lote #1: Reassinar em lote para o perfil ativo (targetOwner).
            controller.batchResignSelectedLibrarySaves()
            assertNotNull(controller.session.value.pendingConfirmation)
            controller.confirmPendingOverwrite()
            awaitCondition { !controller.session.value.isBusy && !controller.session.value.library.isScanning }

            val resignedSfo1 = SaveSfoDocument.parse(File(safSaveDataDir, "BLES00701-SAVE/PARAM.SFO").readBytes())
            val resignedSfoPlain = SaveSfoDocument.parse(File(safSaveDataDir, "NPUB30703-PLAIN/PARAM.SFO").readBytes())
            assertEquals(7u, resignedSfo1.paramsUserId1)
            assertEquals("AABBCCDDEEFF9876", resignedSfo1.accountIdAsciiHex?.uppercase(Locale.ROOT))
            assertEquals(7u, resignedSfoPlain.paramsUserId1)
            assertEquals("AABBCCDDEEFF9876", resignedSfoPlain.accountIdAsciiHex?.uppercase(Locale.ROOT))
            val keysWithNewIdps = syntheticPfdKeys(
                secureIds = mapOf("BLES00701" to sfid1, "BLUS30702" to sfid2),
                consoleId16 = ByteArray(16) { 0x88.toByte() },
            )
            assertTrue(SavePfdEngine.verifyDirectory(File(safSaveDataDir, "BLES00701-SAVE"), keysWithNewIdps).isValid)
            keysWithNewIdps.clear()

            val refreshedOne = controller.session.value.library.items.first { it.folderName == "BLES00701-SAVE" }
            assertEquals("•••• 9876", refreshedOne.maskedAccountId)
            assertFalse(refreshedOne.isCopyProtected)

            // O save não selecionado (BLUS30702-SAVE) permaneceu 100% intocado byte a byte!
            assertArrayEquals(unselectedBeforeBytes, File(safSaveDataDir, "BLUS30702-SAVE/PARAM.SFO").readBytes())

            // Ação em lote #4: Backup .zip verificado em lote.
            val backupsDir = controller.defaultSubdir(SaveToolsSubdir.BACKUPS)
            val priorZips = backupsDir.listFiles().orEmpty().filter { it.name.startsWith("Lib_") }.size
            controller.batchBackupZipSelectedLibrarySaves()
            awaitCondition {
                !controller.session.value.isBusy &&
                    backupsDir.listFiles().orEmpty().count { it.name.startsWith("Lib_") } == priorZips + 2
            }

            val allZips = backupsDir.listFiles().orEmpty().filter { it.extension.equals("zip", ignoreCase = true) }
            val libZips = allZips.filter { it.name.startsWith("Lib_") }
            val safetyAutoZips = allZips.filter { it.name.startsWith("Auto_") }
            assertEquals(2, libZips.size)
            assertTrue("Auto-backups de segurança devem existir antes das mutações em lote", safetyAutoZips.size >= 4)
            for (zip in libZips) {
                val manifest = SaveZipBackupEngine.verifyBackupZip(zip)
                assertTrue(manifest.fileCount >= 2)
            }
        }
        pfdKeys.clear()
    }

    @Test
    fun c01LongSiblingSafFoldersResolveExactTargetWithoutPrefixTruncation() = runBlocking {
        val decoy72 = "BLES00701_" + "A".repeat(62) // exatamente 72 chars (prefixo de truncamento antigo)
        val longAlpha = decoy72 + "_SIBLING_ALPHA_01" // 89 chars (> 72)
        val longBravo = decoy72 + "_SIBLING_BRAVO_02" // 89 chars (> 72)
        assertEquals(72, decoy72.length)
        assertTrue(longAlpha.length > 72 && longBravo.length > 72)

        val sfid = ByteArray(16) { (0x41 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00701" to sfid))

        val safUsbRoot = tmp.newFolder("c01_saf_usb_long_siblings")
        val safSaveData = File(File(safUsbRoot, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }

        createSyntheticSaveInDir(
            parent = safSaveData,
            folderName = decoy72,
            title = "Decoy 72 Save",
            subTitle = "Decoy",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1111111111111111",
            psid16 = ByteArray(16) { 0x11 },
            keys = pfdKeys,
            mtimeMs = 1_700_500_000_000L,
            includeIcon0 = false,
        )
        createSyntheticSaveInDir(
            parent = safSaveData,
            folderName = longAlpha,
            title = "Long Sibling Alpha",
            subTitle = "Alpha",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "2222222222222222",
            psid16 = ByteArray(16) { 0x22 },
            keys = pfdKeys,
            mtimeMs = 1_700_600_000_000L,
            includeIcon0 = false,
        )
        createSyntheticSaveInDir(
            parent = safSaveData,
            folderName = longBravo,
            title = "Long Sibling Bravo",
            subTitle = "Bravo",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "3333333333333333",
            psid16 = ByteArray(16) { 0x33 },
            keys = pfdKeys,
            mtimeMs = 1_700_700_000_000L,
            includeIcon0 = false,
        )

        val decoyBefore = File(safSaveData, "$decoy72/PARAM.SFO").readBytes()
        val alphaBefore = File(safSaveData, "$longAlpha/PARAM.SFO").readBytes()
        val safKey = "content://usb.simulated/tree/c01_long"

        withHarness(safRootMap = mapOf(safKey to safUsbRoot)) { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
            harness.vault.upsertProfile(
                SavedConsoleProfile(
                    id = "c01-owner",
                    label = "C01 Owner",
                    userId8 = "00000008",
                    accountIdHex16 = "DEADBEEF12345678",
                    psidHex32 = "55".repeat(16),
                    idpsHex32 = "66".repeat(16),
                ),
                makeActive = true,
            )

            controller.openSaveLibrarySafKeyForTest(safKey)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            assertEquals(3, controller.session.value.library.items.size)

            val itemBravo = controller.session.value.library.items.first { it.folderName == longBravo }
            assertEquals(longBravo, itemBravo.safRelativeSegments.last())

            // Abrir Bravo jamais pode cair em decoy72 nem em longAlpha.
            controller.openLibrarySave(itemBravo)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }
            assertEquals("Long Sibling Bravo", controller.session.value.openSave?.displayName)
            controller.closeSave()

            // Rejeita segmento adulterado com travessia antes de criar auto-backup ou gravar.
            val traversalTampered = itemBravo.copy(safRelativeSegments = listOf(consoleRootFolderName, "SAVEDATA", "..", decoy72))
            controller.openLibrarySave(traversalTampered)
            awaitCondition { !controller.session.value.isInspecting }
            assertNull(controller.session.value.openSave)

            // Reassina em lote SOMENTE longBravo: decoy72 e longAlpha permanecem byte a byte intactos.
            controller.clearLibrarySelection()
            controller.toggleLibrarySelection(itemBravo.id, itemBravo.sourceRootKey, itemBravo.scanGeneration)
            controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy && !controller.session.value.library.isScanning }

            assertArrayEquals("decoy72 jamais pode ser tocado", decoyBefore, File(safSaveData, "$decoy72/PARAM.SFO").readBytes())
            assertArrayEquals("longAlpha jamais pode ser tocado", alphaBefore, File(safSaveData, "$longAlpha/PARAM.SFO").readBytes())

            val bravoAfterSfo = SaveSfoDocument.parse(File(safSaveData, "$longBravo/PARAM.SFO").readBytes())
            assertEquals(8u, bravoAfterSfo.paramsUserId1)
            assertEquals("DEADBEEF12345678", bravoAfterSfo.accountIdAsciiHex?.uppercase(Locale.ROOT))

            val verifyKeys = syntheticPfdKeys(
                secureIds = mapOf("BLES00701" to sfid),
                consoleId16 = ByteArray(16) { 0x66.toByte() },
            )
            assertTrue(SavePfdEngine.verifyDirectory(File(safSaveData, longBravo), verifyKeys).isFullyVerified)
            verifyKeys.clear()
        }
        pfdKeys.clear()
    }

    @Test
    fun c02AndB05AtomicRootSwitchPreservesPriorLibraryOnFailureAndIsolatesThumbnails() = runBlocking {
        val sfid = ByteArray(16) { (0x21 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00701" to sfid))

        val rootABacking = tmp.newFolder("c02_saf_root_a")
        val saveDataA = File(File(rootABacking, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        createSyntheticSaveInDir(
            parent = saveDataA,
            folderName = "BLES00701-SAVE",
            title = "Root A Save",
            subTitle = "A",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1111222233334444",
            psid16 = ByteArray(16) { 0x11 },
            keys = pfdKeys,
            mtimeMs = 1_700_800_000_000L,
            includeIcon0 = true,
        )

        // Raiz B possui save homônimo (armadilha!) + subpasta com excesso de entradas (> 4096) para falhar o scan.
        val rootBBacking = tmp.newFolder("c02_saf_root_b_failing")
        val saveDataB = File(File(rootBBacking, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        createSyntheticSaveInDir(
            parent = saveDataB,
            folderName = "BLES00701-SAVE",
            title = "Root B Trap Save",
            subTitle = "B",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "9999888877776666",
            psid16 = ByteArray(16) { 0x22 },
            keys = pfdKeys,
            mtimeMs = 1_700_800_000_000L,
            includeIcon0 = true,
        )
        val overflowSaveDirB = File(saveDataB, "BLES99999-OVERFLOW").apply { mkdirs() }
        File(overflowSaveDirB, "PARAM.SFO").writeBytes(buildSyntheticSfoBytes("BLES99999-OVERFLOW", "Overflow"))
        for (i in 0..4_100) {
            File(overflowSaveDirB, "f_$i.bin").createNewFile()
        }
        val trapSfoBefore = File(saveDataB, "BLES00701-SAVE/PARAM.SFO").readBytes()

        // Raiz C válida com mesmo folderName e mesmo mtimeMs para validar chave de cache LRU (B05) e limpeza de verifyResult.
        val rootCBacking = tmp.newFolder("c02_saf_root_c")
        val saveDataC = File(File(rootCBacking, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        createSyntheticSaveInDir(
            parent = saveDataC,
            folderName = "BLES00701-SAVE",
            title = "Root C Save",
            subTitle = "C",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "AAAABBBBCCCCDDDD",
            psid16 = ByteArray(16) { 0x33 },
            keys = pfdKeys,
            mtimeMs = 1_700_800_000_000L,
            includeIcon0 = true,
        )

        val safKeyA = "content://usb.simulated/tree/rootA"
        val safKeyB = "content://usb.simulated/tree/rootB"
        val safKeyC = "content://usb.simulated/tree/rootC"
        val fakeBmp = allocateTestBitmapOrNull()
        val thumbDecodes = AtomicInteger(0)

        withHarness(
            safRootMap = mapOf(safKeyA to rootABacking, safKeyB to rootBBacking, safKeyC to rootCBacking),
            thumbnailDecoder = { _, _ ->
                thumbDecodes.incrementAndGet()
                fakeBmp
            },
        ) { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)

            // 1. Carrega Raiz A, verifica PFD e seleciona item.
            controller.openSaveLibrarySafKeyForTest(safKeyA)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val itemA = controller.session.value.library.items.single()
            assertEquals("saf:$safKeyA", itemA.sourceRootKey)
            controller.toggleLibrarySelection(itemA.id, itemA.sourceRootKey, itemA.scanGeneration)

            controller.batchVerifyPfdSelectedLibrarySaves()
            awaitCondition { !controller.session.value.isBusy && controller.session.value.library.lastBatchVerifyResult != null }
            assertEquals(1, controller.session.value.library.lastBatchVerifyResult?.verifiedOkCount)

            if (fakeBmp != null) {
                assertNotNull(controller.loadLibraryThumbnail(itemA))
                assertEquals(1, thumbDecodes.get())
            }

            // 2. Tenta trocar para Raiz B (que falha no scan): Raiz A DEVE permanecer intacta e ativa!
            controller.openSaveLibrarySafKeyForTest(safKeyB)
            awaitCondition { !controller.session.value.library.isScanning }

            val libAfterFail = controller.session.value.library
            assertEquals("saf:$safKeyA", libAfterFail.committedRootKey)
            assertEquals(safKeyA, libAfterFail.safRootKey)
            assertEquals("saf:$safKeyA", harness.store.preferences.value.lastSaveLibraryUriOrPath)
            assertEquals(setOf(itemA.id), libAfterFail.selectedIds)
            assertEquals("Root A Save", libAfterFail.items.single().title)

            // Executar batch unlock agora DEVE operar em A e NUNCA tocar na armadilha de B!
            controller.batchUnlockCopyLockSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy && !controller.session.value.library.isScanning }
            assertFalse(SaveSfoDocument.parse(File(saveDataA, "BLES00701-SAVE/PARAM.SFO").readBytes()).isCopyProtected)
            assertArrayEquals("Raiz B jamais pode receber escritas de A", trapSfoBefore, File(saveDataB, "BLES00701-SAVE/PARAM.SFO").readBytes())

            // Item órfão com sourceRootKey divergente é recusado.
            val foreignItem = itemA.copy(sourceRootKey = "saf:$safKeyB")
            controller.openLibrarySave(foreignItem)
            awaitCondition { !controller.session.value.isInspecting }
            assertNull(controller.session.value.openSave)

            // 3. Troca para Raiz C válida: limpa lastBatchVerifyResult e isola cache de miniaturas por sourceRootKey (B05).
            controller.openSaveLibrarySafKeyForTest(safKeyC)
            awaitCondition {
                !controller.session.value.library.isScanning &&
                    controller.session.value.library.committedRootKey == "saf:$safKeyC"
            }
            assertNull(
                "lastBatchVerifyResult da raiz anterior deve ser limpo ao comitar nova raiz",
                controller.session.value.library.lastBatchVerifyResult,
            )
            assertTrue(controller.session.value.library.selectedIds.isEmpty())
            val itemC = controller.session.value.library.items.single()
            assertEquals("saf:$safKeyC", itemC.sourceRootKey)
            if (fakeBmp != null) {
                assertNotNull(controller.loadLibraryThumbnail(itemC))
                assertEquals(
                    "Mesmo id e mtime em outra raiz não pode reutilizar miniatura em cache da Raiz A",
                    2,
                    thumbDecodes.get(),
                )
            }
        }
        pfdKeys.clear()
    }

    @Test
    fun a02BatchVerifyNeverCountsMissingTitleKeyAsVerifiedOkOnModifiedProtectedPayload() = runBlocking {
        val secretKey = ByteArray(16) { (0x51 + it).toByte() }
        val signKeys = syntheticPfdKeys(mapOf("BCUS98999" to secretKey))

        val localLibRoot = tmp.newFolder("a02_local_lib")
        val saveDir = createSyntheticSaveInDir(
            parent = localLibRoot,
            folderName = "BCUS98999-TAMPER",
            title = "Protected Payload Tamper Test",
            subTitle = "Slot 1",
            pfdVersion = 4,
            copyProtected = false,
            accountIdAscii = null,
            psid16 = null,
            keys = signKeys,
            mtimeMs = 1_700_900_000_000L,
            includeIcon0 = false,
        )

        // Adultera bytes do payload protegido mantendo EXATAMENTE o mesmo tamanho alinhado em disco.
        val payloadFile = File(saveDir, "SAVEDATA.DAT")
        val tamperedPayload = payloadFile.readBytes().also { bytes ->
            bytes[0] = (bytes[0].toInt() xor 0xFF).toByte()
            bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0x5A).toByte()
        }
        assertEquals(payloadFile.length().toInt(), tamperedPayload.size)
        payloadFile.writeBytes(tamperedPayload)

        val keysWithoutTitleKey = syntheticPfdKeys(emptyMap())
        withHarness { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, keysWithoutTitleKey)

            controller.openSaveLibraryFolder(localLibRoot)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val item = controller.session.value.library.items.single()
            assertEquals(SaveLibraryKeyStatus.MISSING_KEY, item.keyStatus)

            controller.toggleLibrarySelection(item.id, item.sourceRootKey, item.scanGeneration)
            controller.batchVerifyPfdSelectedLibrarySaves()
            awaitCondition { !controller.session.value.isBusy && controller.session.value.library.lastBatchVerifyResult != null }

            val resWithoutKey = controller.session.value.library.lastBatchVerifyResult!!
            assertEquals("Save sem chave de título jamais pode contar como verifiedOkCount", 0, resWithoutKey.verifiedOkCount)
            assertEquals(0, resWithoutKey.failedCount)
            assertEquals(1, resWithoutKey.incompleteMissingKeyCount)
            assertTrue(item.id in resWithoutKey.incompleteSaveIds)

            // Agora importa a chave do título: a verificação completa detecta o HMAC inválido como falha!
            harness.vault.putSecureFileId("BCUS98999", secretKey)
            awaitCondition { controller.session.value.library.items.single().keyStatus == SaveLibraryKeyStatus.KEY_AVAILABLE }

            controller.batchVerifyPfdSelectedLibrarySaves()
            awaitCondition {
                !controller.session.value.isBusy &&
                    controller.session.value.library.lastBatchVerifyResult?.failedCount == 1
            }
            val resWithKey = controller.session.value.library.lastBatchVerifyResult!!
            assertEquals(0, resWithKey.verifiedOkCount)
            assertEquals(1, resWithKey.failedCount)
            assertEquals(0, resWithKey.incompleteMissingKeyCount)
            assertTrue(item.id in resWithKey.failedSaveIds)
        }
        keysWithoutTitleKey.clear()
        signKeys.clear()
    }

    @Test
    fun a04SafMidWriteFailureRollsBackOriginalSaveAndRecordsSafUriInJournal() = runBlocking {
        val sfid = ByteArray(16) { (0x15 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00701" to sfid))

        val safRoot = tmp.newFolder("a04_saf_rollback")
        val safSaveData = File(File(safRoot, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        val targetSaveDir = createSyntheticSaveInDir(
            parent = safSaveData,
            folderName = "BLES00701-SAVE",
            title = "Atomic SAF Rollback Save",
            subTitle = "Original",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1122334455667788",
            psid16 = ByteArray(16) { 0x42 },
            keys = pfdKeys,
            mtimeMs = 1_701_000_000_000L,
            includeIcon0 = false,
        )

        val origSfoBytes = File(targetSaveDir, "PARAM.SFO").readBytes()
        val origDataBytes = File(targetSaveDir, "SAVEDATA.DAT").readBytes()
        val origPfdBytes = File(targetSaveDir, "PARAM.PFD").readBytes()

        val safKey = "content://usb.simulated/tree/a04_root"
        val sawFirstFilePromoted = AtomicBoolean(false)
        val failOnceOnSecondFileWrite = AtomicBoolean(true)
        val tmpWriteSequence = AtomicInteger(0)

        withHarness(
            safRootMap = mapOf(safKey to safRoot),
            safOutputOpenerOverride = { doc, rawFile ->
                val docName = doc.name.orEmpty()
                if (docName.startsWith(".cdk_tmp_")) {
                    assertTrue(
                        "Nome temporário SAF deve ter comprimento fixo <= 25 bytes: $docName",
                        docName.toByteArray(Charsets.UTF_8).size <= 25,
                    )
                }
                // Ordem alfabética em copyLocalDirToSafDirRecursive: 1º PARAM.PFD, 2º PARAM.SFO, 3º SAVEDATA.DAT.
                // Permite que o 1º arquivo (PARAM.PFD) seja integralmente gravado e promovido para v2,
                // e injeta falha genuinamente DEPOIS da promoção do 1º arquivo, durante a escrita do 2º (PARAM.SFO)!
                if (docName.startsWith(".cdk_tmp_") &&
                    tmpWriteSequence.incrementAndGet() == 2 &&
                    failOnceOnSecondFileWrite.compareAndSet(true, false)
                ) {
                    val currentPfdOnSaf = File(targetSaveDir, "PARAM.PFD")
                    if (currentPfdOnSaf.isFile && !currentPfdOnSaf.readBytes().contentEquals(origPfdBytes)) {
                        sawFirstFilePromoted.set(true)
                    }
                    val underlying = rawFile.outputStream()
                    object : OutputStream() {
                        private var written = 0
                        override fun write(b: Int) {
                            if (++written > 16) {
                                underlying.close()
                                throw IOException("Simulated mid-write USB disconnect after first file promoted")
                            }
                            underlying.write(b)
                        }
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            val partial = minOf(len, 16)
                            if (partial > 0) underlying.write(b, off, partial)
                            underlying.close()
                            throw IOException("Simulated mid-write USB disconnect after first file promoted")
                        }
                        override fun close() = underlying.close()
                    }
                } else {
                    rawFile.outputStream()
                }
            },
        ) { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
            harness.vault.upsertProfile(
                SavedConsoleProfile(
                    id = "a04-new-owner",
                    label = "New Owner",
                    userId8 = "00000009",
                    accountIdHex16 = "FEDCBA9876543210",
                    psidHex32 = "AA".repeat(16),
                    idpsHex32 = "BB".repeat(16),
                ),
                makeActive = true,
            )

            controller.openSaveLibrarySafKeyForTest(safKey)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val item = controller.session.value.library.items.single()
            controller.toggleLibrarySelection(item.id, item.sourceRootKey, item.scanGeneration)

            controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy }

            assertTrue(
                "A falha DEVE ocorrer genuinamente depois que o 1º arquivo (PARAM.PFD) já foi promovido para v2",
                sawFirstFilePromoted.get(),
            )
            // Todos os arquivos originais (inclusive PARAM.PFD que já havia sido promovido antes da falha!) foram restaurados!
            assertArrayEquals("PARAM.SFO original deve ser restaurado", origSfoBytes, File(targetSaveDir, "PARAM.SFO").readBytes())
            assertArrayEquals("SAVEDATA.DAT original deve permanecer intacto", origDataBytes, File(targetSaveDir, "SAVEDATA.DAT").readBytes())
            assertArrayEquals("PARAM.PFD já promovido deve ser revertido ao original", origPfdBytes, File(targetSaveDir, "PARAM.PFD").readBytes())
            assertTrue(
                "Nenhum temporário .cdk_tmp_ ou .cdk_bak_ pode sobrar após rollback",
                targetSaveDir.listFiles().orEmpty().none { it.name.startsWith(".cdk_") },
            )
            assertTrue(SavePfdEngine.verifyDirectory(targetSaveDir, pfdKeys).isFullyVerified)

            // Journal deve registrar identidade real SAF (não apenas o nome curto da pasta) e fase ROLLED_BACK.
            val pending = controller.journal.listPending()
            assertEquals(1, pending.size)
            val tx = pending.single()
            assertEquals("ROLLED_BACK", tx.phase)
            assertTrue(
                "targetIdentifier deve registrar URI/identidade SAF completa: ${tx.targetIdentifier}",
                tx.targetIdentifier.startsWith(safKey) && tx.targetIdentifier.endsWith("BLES00701-SAVE"),
            )
        }
        pfdKeys.clear()
    }

    @Test
    fun bR04SafNoRenameToProviderPromotionFailureAndRollbackFailedScenarios() = runBlocking {
        val sfid = ByteArray(16) { (0x19 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00701" to sfid))

        // 1) Cenário No-renameTo Provider (sucesso via cópia verificada + falha após 1º arquivo promovido revertendo tudo):
        val safRootNoRename = tmp.newFolder("br04_no_rename")
        val saveDataNoRename = File(File(safRootNoRename, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        val saveNoRename = createSyntheticSaveInDir(
            parent = saveDataNoRename,
            folderName = "BLES00701-SAVE",
            title = "No Rename Provider Save",
            subTitle = "Slot 1",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1122334455667788",
            psid16 = ByteArray(16) { 0x42 },
            keys = pfdKeys,
            mtimeMs = 1_701_050_000_000L,
            includeIcon0 = false,
        )
        val safKeyNoRename = "content://usb.simulated/tree/br04_no_rename"
        val failSecondFileOnNoRename = AtomicBoolean(false)
        val noRenameTmpWriteIndex = AtomicInteger(0)
        val sawPromotedOnNoRename = AtomicBoolean(false)
        lateinit var unlockedPfdSnapshot: ByteArray
        lateinit var unlockedSfoSnapshot: ByteArray
        lateinit var unlockedDataSnapshot: ByteArray

        withHarness(
            safRootMap = mapOf(safKeyNoRename to safRootNoRename),
            safDocRenamerOverride = { _, _ -> false },
            safOutputOpenerOverride = { doc, rawFile ->
                val docName = doc.name.orEmpty()
                if (failSecondFileOnNoRename.get() &&
                    docName.startsWith(".cdk_tmp_") &&
                    noRenameTmpWriteIndex.incrementAndGet() == 2
                ) {
                    failSecondFileOnNoRename.set(false)
                    if (!File(saveNoRename, "PARAM.PFD").readBytes().contentEquals(unlockedPfdSnapshot)) {
                        sawPromotedOnNoRename.set(true)
                    }
                    throw IOException("No-rename provider failed on 2nd file")
                }
                rawFile.outputStream()
            },
        ) { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
            harness.vault.upsertProfile(
                SavedConsoleProfile(
                    id = "br04-owner",
                    label = "BR04 Owner",
                    userId8 = "00000009",
                    accountIdHex16 = "FEDCBA9876543210",
                    psidHex32 = "AA".repeat(16),
                    idpsHex32 = "BB".repeat(16),
                ),
                makeActive = true,
            )

            controller.openSaveLibrarySafKeyForTest(safKeyNoRename)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val item1 = controller.session.value.library.items.single()
            controller.toggleLibrarySelection(item1.id, item1.sourceRootKey, item1.scanGeneration)

            // 1a) Sucesso completo sem renameTo:
            controller.batchUnlockCopyLockSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy && !controller.session.value.library.isScanning }
            assertFalse(SaveSfoDocument.parse(File(saveNoRename, "PARAM.SFO").readBytes()).isCopyProtected)
            assertTrue(saveNoRename.listFiles().orEmpty().none { it.name.startsWith(".cdk_") })
            assertTrue(SavePfdEngine.verifyDirectory(saveNoRename, pfdKeys).isFullyVerified)

            unlockedPfdSnapshot = File(saveNoRename, "PARAM.PFD").readBytes()
            unlockedSfoSnapshot = File(saveNoRename, "PARAM.SFO").readBytes()
            unlockedDataSnapshot = File(saveNoRename, "SAVEDATA.DAT").readBytes()

            // 1b) Falha após promoção do 1º arquivo sem renameTo -> rollback restaura tudo via fallback!
            failSecondFileOnNoRename.set(true)
            controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy }
            assertTrue(sawPromotedOnNoRename.get())
            assertArrayEquals(unlockedPfdSnapshot, File(saveNoRename, "PARAM.PFD").readBytes())
            assertArrayEquals(unlockedSfoSnapshot, File(saveNoRename, "PARAM.SFO").readBytes())
            assertArrayEquals(unlockedDataSnapshot, File(saveNoRename, "SAVEDATA.DAT").readBytes())
            assertEquals("ROLLED_BACK", controller.journal.listPending().single().phase)
        }

        // 2) Cenário Promotion Failure (tmpDoc.renameTo(fileName) falha após mover existingOld para .cdk_bak_):
        val safRootPromoFail = tmp.newFolder("br04_promo_fail")
        val saveDataPromoFail = File(File(safRootPromoFail, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        val savePromoFail = createSyntheticSaveInDir(
            parent = saveDataPromoFail,
            folderName = "BLES00701-SAVE",
            title = "Promotion Failure Save",
            subTitle = "Slot 2",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1122334455667788",
            psid16 = ByteArray(16) { 0x42 },
            keys = pfdKeys,
            mtimeMs = 1_701_060_000_000L,
            includeIcon0 = false,
        )
        val promoOrigPfd = File(savePromoFail, "PARAM.PFD").readBytes()
        val promoOrigSfo = File(savePromoFail, "PARAM.SFO").readBytes()
        val promoOrigData = File(savePromoFail, "SAVEDATA.DAT").readBytes()
        val safKeyPromoFail = "content://usb.simulated/tree/br04_promo_fail"
        val failPromotionOnce = AtomicBoolean(true)
        val sawPfdPromotedBeforeSfoPromoFail = AtomicBoolean(false)

        withHarness(
            safRootMap = mapOf(safKeyPromoFail to safRootPromoFail),
            safDocRenamerOverride = { doc, newName ->
                val curName = doc.name.orEmpty()
                if (curName.startsWith(".cdk_tmp_") && newName == "PARAM.SFO" && failPromotionOnce.compareAndSet(true, false)) {
                    if (!File(savePromoFail, "PARAM.PFD").readBytes().contentEquals(promoOrigPfd)) {
                        sawPfdPromotedBeforeSfoPromoFail.set(true)
                    }
                    false
                } else {
                    doc.renameTo(newName)
                }
            },
        ) { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
            harness.vault.upsertProfile(
                SavedConsoleProfile(
                    id = "br04-owner-2",
                    label = "BR04 Owner 2",
                    userId8 = "00000009",
                    accountIdHex16 = "FEDCBA9876543210",
                    psidHex32 = "AA".repeat(16),
                    idpsHex32 = "BB".repeat(16),
                ),
                makeActive = true,
            )

            controller.openSaveLibrarySafKeyForTest(safKeyPromoFail)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val promoItem = controller.session.value.library.items.single()
            controller.toggleLibrarySelection(promoItem.id, promoItem.sourceRootKey, promoItem.scanGeneration)
            controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy }

            assertTrue(sawPfdPromotedBeforeSfoPromoFail.get())
            assertArrayEquals(promoOrigPfd, File(savePromoFail, "PARAM.PFD").readBytes())
            assertArrayEquals(promoOrigSfo, File(savePromoFail, "PARAM.SFO").readBytes())
            assertArrayEquals(promoOrigData, File(savePromoFail, "SAVEDATA.DAT").readBytes())
            assertTrue(savePromoFail.listFiles().orEmpty().none { it.name.startsWith(".cdk_") })
            assertEquals("ROLLED_BACK", controller.journal.listPending().single().phase)
        }

        // 3) Cenário Rollback Failure (ROLLBACK_FAILED + preservação de .cdk_bak_ em disco quando restore local falha):
        val safRootRbFail = tmp.newFolder("br04_rb_fail")
        val saveDataRbFail = File(File(safRootRbFail, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        val saveRbFail = createSyntheticSaveInDir(
            parent = saveDataRbFail,
            folderName = "BLES00701-SAVE",
            title = "Rollback Failure Save",
            subTitle = "Slot 3",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1122334455667788",
            psid16 = ByteArray(16) { 0x42 },
            keys = pfdKeys,
            mtimeMs = 1_701_070_000_000L,
            includeIcon0 = false,
        )
        val rbOrigSfo = File(saveRbFail, "PARAM.SFO").readBytes()
        val safKeyRbFail = "content://usb.simulated/tree/br04_rb_fail"
        val usbDead = AtomicBoolean(false)

        withHarness(
            safRootMap = mapOf(safKeyRbFail to safRootRbFail),
            safDocRenamerOverride = { doc, newName ->
                if (usbDead.get()) {
                    false
                } else if (doc.name.orEmpty().startsWith(".cdk_tmp_") && newName == "PARAM.SFO") {
                    usbDead.set(true)
                    false
                } else {
                    doc.renameTo(newName)
                }
            },
            safOutputOpenerOverride = { _, rawFile ->
                if (usbDead.get()) {
                    throw IOException("USB permanently disconnected during rollback")
                }
                rawFile.outputStream()
            },
        ) { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
            harness.vault.upsertProfile(
                SavedConsoleProfile(
                    id = "br04-owner-3",
                    label = "BR04 Owner 3",
                    userId8 = "00000009",
                    accountIdHex16 = "FEDCBA9876543210",
                    psidHex32 = "AA".repeat(16),
                    idpsHex32 = "BB".repeat(16),
                ),
                makeActive = true,
            )

            controller.openSaveLibrarySafKeyForTest(safKeyRbFail)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val rbItem = controller.session.value.library.items.single()
            controller.toggleLibrarySelection(rbItem.id, rbItem.sourceRootKey, rbItem.scanGeneration)
            controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy }

            val preservedBak = saveRbFail.listFiles().orEmpty()
                .singleOrNull { it.name.startsWith(".cdk_bak_") }
            assertNotNull("Quando o rollback falha, .cdk_bak_ jamais pode ser apagado", preservedBak)
            assertTrue(
                "Backup SAF preservado deve ter tamanho fixo <= 25 bytes: ${preservedBak!!.name}",
                preservedBak.name.toByteArray(Charsets.UTF_8).size <= 25,
            )
            assertArrayEquals(rbOrigSfo, preservedBak.readBytes())

            val pendingTx = controller.journal.listPending().single()
            assertEquals("ROLLBACK_FAILED", pendingTx.phase)
            assertEquals(SaveErrorCode.IO_ERROR, pendingTx.errorCode)
            awaitCondition { controller.session.value.pendingTransactions.any { it.id == pendingTx.id && it.phase == "ROLLBACK_FAILED" } }

            val backupsDir = controller.defaultSubdir(SaveToolsSubdir.BACKUPS)
            val safetyZip = backupsDir.listFiles().orEmpty().single { it.name.startsWith("Auto_SafBatch_") }
            assertEquals(3, SaveZipBackupEngine.verifyBackupZip(safetyZip).fileCount)
        }

        pfdKeys.clear()
    }

    @Test
    fun m02M04M05M06M14AndQa3M10CancelScanStreamingPfdCanonicalKeyLowercaseAndAtomicRemoteImport() = runBlocking {
        val sfid = ByteArray(16) { (0x35 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00111" to sfid))

        // 1. M04: SavePfdEngine.inspectHeaderSummary lê apenas cabeçalho + tabela ativa (~1.1 KiB << 32 KiB).
        val sampleRoot = tmp.newFolder("m04_sample")
        val sampleSave = createSyntheticSaveInDir(
            parent = sampleRoot,
            folderName = "BLES00111-SAVE01",
            title = "Header Summary Save",
            subTitle = "M04",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = null,
            psid16 = null,
            keys = pfdKeys,
            mtimeMs = 1_701_100_000_000L,
            includeIcon0 = false,
        )
        val fullPfdBytes = File(sampleSave, "PARAM.PFD").readBytes()
        var bytesReadFromStream = 0
        val countingInput = object : InputStream() {
            private val delegate = ByteArrayInputStream(fullPfdBytes)
            override fun read(): Int = delegate.read().also { if (it >= 0) bytesReadFromStream++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                delegate.read(b, off, len).also { if (it > 0) bytesReadFromStream += it }
        }
        val summary = SavePfdEngine.inspectHeaderSummary(countingInput, knownFileSize = fullPfdBytes.size.toLong())
        assertEquals(4, summary.version)
        assertEquals(listOf("SAVEDATA.DAT"), summary.protectedFileNames)
        assertTrue("Leitura leve de PFD não pode carregar os 32 KiB inteiros: lido=$bytesReadFromStream", bytesReadFromStream in 512..4_096)

        // 2. M05, M06 & QA3-M10: Pasta renomeada + param.sfo/param.pfd em minúsculas + userId mascarado.
        val localLibRoot = tmp.newFolder("m05_m06_local_lib")
        val renamedLowerDir = File(localLibRoot, "MY_CUSTOM_RENAMED_BACKUP").apply { mkdirs() }
        File(sampleSave, "PARAM.SFO").copyTo(File(renamedLowerDir, "param.sfo"))
        File(sampleSave, "PARAM.PFD").copyTo(File(renamedLowerDir, "param.pfd"))
        File(sampleSave, "SAVEDATA.DAT").copyTo(File(renamedLowerDir, "SAVEDATA.DAT"))

        val slowDelayMs = AtomicInteger(0)
        val slowSafRoot = tmp.newFolder("m02_slow_saf")
        val slowSafSaveData = File(File(slowSafRoot, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        createSyntheticSaveInDir(
            parent = slowSafSaveData,
            folderName = "BLES00111-SLOW",
            title = "Slow Saf",
            subTitle = "M02",
            pfdVersion = null,
            copyProtected = false,
            accountIdAscii = null,
            psid16 = null,
            keys = null,
            mtimeMs = 1_701_200_000_000L,
            includeIcon0 = false,
        )
        val slowSafKey = "content://usb.simulated/tree/m02_slow"

        FakeLoopbackHttpServer(
            requireAdminUnlock = false,
            adminPwd = "",
            idps1 = "0000000100850009",
            idps2 = "1122334455667788",
            psid1 = "AABBCCDDEEFF0011",
            psid2 = "2233445566778899",
        ).use { httpServer ->
            FakeLoopbackFtpServer(
                existingDirs = mutableSetOf(
                    "/dev_hdd0",
                    "/dev_hdd0/home",
                    "/dev_hdd0/home/00000001",
                    "/dev_hdd0/home/00000001/exdata",
                ),
            ).use { ftpServer ->
                ftpServer.storedFiles["/dev_hdd0/home/00000001/localusername"] = "Carlos\n".encodeToByteArray()
                ftpServer.storedFiles["/dev_hdd0/home/00000001/exdata/act.dat"] = ByteArray(4_152) { 0x2A }
                ftpServer.failRetrPaths += "/dev_hdd0/home/00000001/exdata/act.dat"

                withHarness(
                    ftpPortOverride = ftpServer.port,
                    safRootMap = mapOf(slowSafKey to slowSafRoot),
                    onSafInputOpened = {
                        val d = slowDelayMs.get()
                        if (d > 0) Thread.sleep(d.toLong())
                    },
                ) { harness ->
                    val controller = harness.controller
                    populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
                    val initialOwner = SavedConsoleProfile(
                        id = "m14-prior-active",
                        label = "Perfil Original",
                        userId8 = "00000005",
                        accountIdHex16 = "1234567890ABCDEF",
                        psidHex32 = "33".repeat(16),
                        idpsHex32 = "44".repeat(16),
                    )
                    harness.vault.upsertProfile(initialOwner, makeActive = true)

                    // M14: Falha de rede ao baixar act.dat aborta atomicamente sem mutar o cofre nem trocar perfil ativo!
                    val console = ConsoleProfile(
                        id = "con-m14",
                        name = "Console M14",
                        host = "127.0.0.1",
                        port = httpServer.port,
                    )
                    val users = controller.fetchRemoteUsersForKeys(console).getOrThrow()
                    val failedImport = controller.importProfilesAndOptionalActDatFromPs3(
                        console = console,
                        selectedUsers = users,
                        readXRegistryAccountId = false,
                        alsoImportActDatForUserId = "00000001",
                        setFirstActive = true,
                    )
                    assertTrue("Falha de rede no act.dat deve retornar falha", failedImport.isFailure)
                    assertEquals("Nenhum perfil novo deve ser gravado quando act.dat falha na rede", 1, harness.vault.status().profiles.size)
                    assertEquals("m14-prior-active", harness.vault.getActiveProfile()?.id)
                    assertNull(harness.vault.loadActDat())

                    // M05 + M06 + QA3-M10: Scan da pasta renomeada com param.sfo e param.pfd em minúsculas.
                    controller.openSaveLibraryFolder(localLibRoot)
                    awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
                    val item = controller.session.value.library.items.single()
                    assertEquals("param.sfo", item.sfoFileName)
                    assertEquals("param.pfd", item.pfdFileName)
                    assertEquals(SaveLibraryKeyStatus.KEY_AVAILABLE, item.keyStatus)
                    assertEquals("•••• 0001", item.maskedUserId)
                    assertEquals("•••• 0001", formatLibraryOwnerMaskOrNull(item.maskedAccountId, item.maskedUserId))
                    assertEquals("•••• 0001", formatLibraryOwnerMaskOrNull(null, "00000001"))
                    assertNull(formatLibraryOwnerMaskOrNull(null, null))

                    // Verify, Unlock e Resign funcionam com pasta renomeada + minúsculas!
                    controller.toggleLibrarySelection(item.id, item.sourceRootKey, item.scanGeneration)
                    controller.batchVerifyPfdSelectedLibrarySaves()
                    awaitCondition { !controller.session.value.isBusy && controller.session.value.library.lastBatchVerifyResult != null }
                    assertEquals(1, controller.session.value.library.lastBatchVerifyResult?.verifiedOkCount)

                    controller.batchUnlockCopyLockSelectedLibrarySaves(requireConfirmation = false)
                    awaitCondition { !controller.session.value.isBusy && !controller.session.value.library.isScanning }
                    controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
                    awaitCondition { !controller.session.value.isBusy && !controller.session.value.library.isScanning }

                    val verifyNewIdps = syntheticPfdKeys(
                        secureIds = mapOf("BLES00111" to sfid),
                        consoleId16 = ByteArray(16) { 0x44.toByte() },
                    )
                    assertEquals(
                        "M-R07: nomes físicos em minúsculas devem ser preservados sem renomear para maiúsculas",
                        listOf("SAVEDATA.DAT", "param.pfd", "param.sfo"),
                        renamedLowerDir.listFiles()!!.map { it.name }.sorted(),
                    )
                    assertTrue(SavePfdEngine.verifyDirectory(renamedLowerDir, verifyNewIdps).isFullyVerified)
                    verifyNewIdps.clear()

                    // M02: cancelLibraryScan() e endSession() limpam isScanning imediatamente preservando a raiz anterior!
                    slowDelayMs.set(250)
                    controller.openSaveLibrarySafKeyForTest(slowSafKey)
                    awaitCondition { controller.session.value.library.isScanning }
                    controller.cancelLibraryScan()
                    assertFalse(controller.session.value.library.isScanning)
                    assertEquals("dir:${localLibRoot.absolutePath}", controller.session.value.library.committedRootKey)

                    controller.openSaveLibrarySafKeyForTest(slowSafKey)
                    awaitCondition { controller.session.value.library.isScanning }
                    controller.endSession()
                    assertFalse("endSession() deve resetar library.isScanning = false", controller.session.value.library.isScanning)
                    slowDelayMs.set(0)
                }
            }
        }
        pfdKeys.clear()
    }

    @Test
    fun aR01M06AndM08StaleGenerationConfirmationRefusedManualKeyIsolatedAndVerifyGuarded() = runBlocking {
        val sfid = ByteArray(16) { (0x45 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00701" to sfid))

        val libRoot = tmp.newFolder("ar01_local_lib")
        val saveDir = createSyntheticSaveInDir(
            parent = libRoot,
            folderName = "BLES00701-SAVE",
            title = "Generation Guarded Save",
            subTitle = "Gen Test",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1111222233334444",
            psid16 = ByteArray(16) { 0x11 },
            keys = pfdKeys,
            mtimeMs = 1_701_300_000_000L,
            includeIcon0 = false,
        )
        val auxDir = File(saveDir, "AUX_REPLAY").apply { mkdirs() }
        val auxPayload = "replay-frame-data-001".encodeToByteArray()
        File(auxDir, "FRAME01.BIN").writeBytes(auxPayload)
        val sfoGenNBytes = File(saveDir, "PARAM.SFO").readBytes()

        withHarness { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
            harness.vault.upsertProfile(
                SavedConsoleProfile(
                    id = "ar01-owner",
                    label = "AR01 Owner",
                    userId8 = "00000006",
                    accountIdHex16 = "AABBCCDD11223344",
                    psidHex32 = "66".repeat(16),
                    idpsHex32 = "77".repeat(16),
                ),
                makeActive = true,
            )

            controller.openSaveLibraryFolder(libRoot)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val genN = controller.session.value.library.committedScanGeneration
            assertTrue(genN > 0L)
            val staleItemGenN = controller.session.value.library.items.single()
            assertEquals(genN, staleItemGenN.scanGeneration)

            controller.toggleLibrarySelection(staleItemGenN.id, staleItemGenN.sourceRootKey, staleItemGenN.scanGeneration)

            // M-R08: Verifica em N -> resultado publicado; re-escanear a MESMA raiz para N+1 limpa lastBatchVerifyResult!
            controller.batchVerifyPfdSelectedLibrarySaves()
            awaitCondition { !controller.session.value.isBusy && controller.session.value.library.lastBatchVerifyResult != null }
            assertEquals(1, controller.session.value.library.lastBatchVerifyResult?.verifiedOkCount)

            // A-R01: Cria confirmação pendente na geração N, depois re-escaneia a MESMA raiz para N+1 antes de confirmar!
            controller.batchResignSelectedLibrarySaves(requireConfirmation = true)
            val pendingFromGenN = controller.session.value.pendingConfirmation
            assertNotNull(pendingFromGenN)
            assertEquals(genN, pendingFromGenN?.expectedLibraryScanGeneration)

            controller.refreshSaveLibrary()
            awaitCondition {
                !controller.session.value.library.isScanning &&
                    controller.session.value.library.committedScanGeneration > genN
            }
            val genNPlus1 = controller.session.value.library.committedScanGeneration
            assertEquals(genN + 1L, genNPlus1)
            assertNull(
                "M-R08: lastBatchVerifyResult da geração N deve ser limpo ao comitar N+1",
                controller.session.value.library.lastBatchVerifyResult,
            )

            // Confirmar a confirmação obsoleta da geração N DEVE ser recusado sem tocar no disco!
            controller.confirmPendingOverwrite()
            awaitCondition { !controller.session.value.isBusy }
            assertArrayEquals(
                "A-R01: Confirmação obsoleta da geração N jamais pode alterar o save após rescan para N+1",
                sfoGenNBytes,
                File(saveDir, "PARAM.SFO").readBytes(),
            )

            // Tentar abrir o item obsoleto da geração N também é recusado!
            controller.openLibrarySave(staleItemGenN)
            awaitCondition { !controller.session.value.isInspecting }
            assertNull(controller.session.value.openSave)

            // M-R06 + A-R05: Define chave manual global conflitante de outro save e executa batch unlock + batch resign na geração N+1!
            controller.setManualTitleKeyHex("FF".repeat(16))
            assertTrue(controller.session.value.hasManualTitleKey)

            controller.batchUnlockCopyLockSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy && !controller.session.value.library.isScanning }
            controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy && !controller.session.value.library.isScanning }

            val afterSfo = SaveSfoDocument.parse(File(saveDir, "PARAM.SFO").readBytes())
            assertFalse(afterSfo.isCopyProtected)
            assertEquals("AABBCCDD11223344", afterSfo.accountIdAsciiHex?.uppercase(Locale.ROOT))
            assertArrayEquals(
                "A-R05: Arquivo em subpasta auxiliar deve sobreviver byte a byte ao batch unlock e resign",
                auxPayload,
                File(saveDir, "AUX_REPLAY/FRAME01.BIN").readBytes(),
            )
            val verifyResignedKeys = syntheticPfdKeys(
                secureIds = mapOf("BLES00701" to sfid),
                consoleId16 = ByteArray(16) { 0x77.toByte() },
            )
            assertTrue(SavePfdEngine.verifyDirectory(saveDir, verifyResignedKeys).isFullyVerified)
            verifyResignedKeys.clear()
        }
        pfdKeys.clear()
    }

    @Test
    fun aR03A06CR01AndMR01AtomicVaultCommitExactLongUsbExportFailClosedMirrorAndStreamingCursor() = runBlocking {
        val sfid = ByteArray(16) { (0x52 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00701" to sfid))

        // 1) A-R03: Spy sobre SaveVaultBackend provando chamada atômica única a commitRemoteProfilesAndOptionalActDat!
        val commitCalls = AtomicInteger(0)
        val separateSaveActCalls = AtomicInteger(0)
        val separateUpsertCalls = AtomicInteger(0)
        val backingVault = InMemorySaveProfileVault()
        val spyVault = object : SaveVaultBackend by backingVault {
            override fun commitRemoteProfilesAndOptionalActDat(
                profiles: List<SavedConsoleProfile>,
                actDatBytes: ByteArray?,
                activateProfileId: String?,
            ): SaveVaultStatus {
                commitCalls.incrementAndGet()
                return backingVault.commitRemoteProfilesAndOptionalActDat(profiles, actDatBytes, activateProfileId)
            }
            override fun saveActDat(bytes: ByteArray): SaveVaultStatus {
                separateSaveActCalls.incrementAndGet()
                return backingVault.saveActDat(bytes)
            }
            override fun upsertProfile(profile: SavedConsoleProfile, makeActive: Boolean): SaveVaultStatus {
                separateUpsertCalls.incrementAndGet()
                return backingVault.upsertProfile(profile, makeActive)
            }
        }

        FakeLoopbackHttpServer(
            requireAdminUnlock = false,
            adminPwd = "",
            idps1 = "0000000100850009",
            idps2 = "1122334455667788",
            psid1 = "AABBCCDDEEFF0011",
            psid2 = "2233445566778899",
        ).use { httpServer ->
            FakeLoopbackFtpServer(
                existingDirs = mutableSetOf(
                    "/dev_hdd0",
                    "/dev_hdd0/home",
                    "/dev_hdd0/home/00000001",
                    "/dev_hdd0/home/00000001/exdata",
                    "/dev_hdd0/home/00000002",
                ),
            ).use { ftpServer ->
                val actDatBlob = ByteArray(4_152) { 0x5A }
                ftpServer.storedFiles["/dev_hdd0/home/00000001/localusername"] = "PlayerOne\n".encodeToByteArray()
                ftpServer.storedFiles["/dev_hdd0/home/00000002/localusername"] = "PlayerTwo\n".encodeToByteArray()
                ftpServer.storedFiles["/dev_hdd0/home/00000001/exdata/act.dat"] = actDatBlob

                withHarness(
                    ftpPortOverride = ftpServer.port,
                    vaultOverride = spyVault,
                ) { harness ->
                    val console = ConsoleProfile(
                        id = "con-ar03",
                        name = "PS3 AR03",
                        host = "127.0.0.1",
                        port = httpServer.port,
                    )
                    val users = harness.controller.fetchRemoteUsersForKeys(console).getOrThrow()
                    val res = harness.controller.importProfilesAndOptionalActDatFromPs3(
                        console = console,
                        selectedUsers = users,
                        readXRegistryAccountId = false,
                        alsoImportActDatForUserId = "00000001",
                        setFirstActive = true,
                    ).getOrThrow()

                    assertEquals(2, res.profilesImported)
                    assertTrue(res.actDatImported)
                    assertEquals("Deve realizar exatamente 1 commit atômico no cofre", 1, commitCalls.get())
                    assertEquals("Não deve chamar saveActDat separado", 0, separateSaveActCalls.get())
                    assertEquals("Não deve chamar upsertProfile em loop separado", 0, separateUpsertCalls.get())
                    assertArrayEquals(actDatBlob, backingVault.loadActDat())
                }
            }
        }

        // 2) A-R06: Exportação USB SAF preserva nome original exato (> 72 chars) sem truncar para 72 chars!
        val decoy72 = "BLES00701_" + "D".repeat(62)
        val exact89Name = decoy72 + "_FULL_UNTRUNCATED"
        assertEquals(72, decoy72.length)
        assertEquals(89, exact89Name.length)

        val localOpenRoot = tmp.newFolder("ar06_local_open")
        val localSave89 = createSyntheticSaveInDir(
            parent = localOpenRoot,
            folderName = exact89Name,
            title = "Exact 89 USB Export",
            subTitle = "Full Segment",
            pfdVersion = 4,
            copyProtected = false,
            accountIdAscii = "1122334455667788",
            psid16 = ByteArray(16) { 0x21 },
            keys = pfdKeys,
            mtimeMs = 1_701_400_000_000L,
            includeIcon0 = false,
        )
        File(localSave89, "SUB_AUX").mkdirs()
        val usbAuxBytes = "aux-usb-export-bytes".encodeToByteArray()
        File(localSave89, "SUB_AUX/EXTRA.BIN").writeBytes(usbAuxBytes)

        val usbBackingRoot = tmp.newFolder("ar06_usb_root")
        val usbSaveDataDir = File(File(usbBackingRoot, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        createSyntheticSaveInDir(
            parent = usbSaveDataDir,
            folderName = decoy72,
            title = "Decoy 72 On USB",
            subTitle = "Must Stay Intact",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "9999999999999999",
            psid16 = ByteArray(16) { 0x99.toByte() },
            keys = pfdKeys,
            mtimeMs = 1_701_400_000_000L,
            includeIcon0 = false,
        )
        val decoySfoBefore = File(usbSaveDataDir, "$decoy72/PARAM.SFO").readBytes()
        val usbKey = "content://usb.simulated/tree/ar06_usb"

        withHarness(safRootMap = mapOf(usbKey to usbBackingRoot)) { harness ->
            val controller = harness.controller
            controller.openLocalSaveFolder(localSave89)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }

            // Primeira exportação: não colide com decoy72 (cria PS3/SAVEDATA/<exact89Name> sem truncar)!
            controller.exportOpenSaveToUsbSafKeyForTest(usbKey)
            awaitCondition { !controller.session.value.isBusy }
            assertNull("Não pode colidir falsamente com decoy72", controller.session.value.pendingConfirmation)
            assertArrayEquals("decoy72 jamais pode ser tocado", decoySfoBefore, File(usbSaveDataDir, "$decoy72/PARAM.SFO").readBytes())
            val exported89Dir = File(usbSaveDataDir, exact89Name)
            assertTrue("Pasta exata de 89 chars deve existir no USB", exported89Dir.isDirectory)
            assertArrayEquals(usbAuxBytes, File(exported89Dir, "SUB_AUX/EXTRA.BIN").readBytes())

            // Segunda exportação: detecta colisão na pasta de 89 chars e grava identidade exata no plano de confirmação!
            controller.exportOpenSaveToUsbSafKeyForTest(usbKey)
            awaitCondition { !controller.session.value.isBusy && controller.session.value.pendingConfirmation != null }
            val confirmPlan = controller.session.value.pendingConfirmation!!
            assertTrue(confirmPlan.targetLabel.endsWith(exact89Name))
            assertTrue(confirmPlan.usbExportTargetIdentity.orEmpty().contains(exact89Name))
            controller.confirmPendingOverwrite()
            awaitCondition { !controller.session.value.isBusy }
            assertArrayEquals(decoySfoBefore, File(usbSaveDataDir, "$decoy72/PARAM.SFO").readBytes())
        }

        // 3) C-R01: Falha fechada durante espelhamento SAF em batch se filho tiver nome nulo/em branco ou tipo indeterminado!
        val brokenSafRoot = tmp.newFolder("cr01_batch_root")
        val brokenSaveDir = createSyntheticSaveInDir(
            parent = brokenSafRoot,
            folderName = "BLES00701-BROKEN",
            title = "Broken SAF Child Save",
            subTitle = "CR01",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1122334455667788",
            psid16 = ByteArray(16) { 0x11 },
            keys = pfdKeys,
            mtimeMs = 1_701_450_000_000L,
            includeIcon0 = false,
        )
        val brokenOrigSfo = File(brokenSaveDir, "PARAM.SFO").readBytes()
        val injectNamelessNow = AtomicBoolean(false)
        val namelessDeleted = AtomicBoolean(false)
        val namelessBackingFile = object : File(brokenSaveDir, "nameless_injected") {
            override fun getName(): String? = null
            override fun isDirectory(): Boolean = false
            override fun isFile(): Boolean = false
            override fun lastModified(): Long = 0L
            override fun length(): Long = 0L
            override fun canRead(): Boolean = false
            override fun canWrite(): Boolean = true
            override fun delete(): Boolean {
                namelessDeleted.set(true)
                return true
            }
            override fun exists(): Boolean = true
            override fun listFiles(): Array<File>? = emptyArray()
            override fun renameTo(dest: File): Boolean = false
        }
        val wrappedSaveBackingDir = object : File(brokenSaveDir.path) {
            override fun listFiles(): Array<File>? {
                val base = brokenSaveDir.listFiles() ?: emptyArray()
                return if (injectNamelessNow.get()) base + namelessBackingFile else base
            }
            override fun delete(): Boolean = false
            override fun renameTo(dest: File): Boolean = false
        }
        val wrappedBrokenTree = DocumentFile.fromFile(
            object : File(brokenSafRoot.path) {
                override fun listFiles(): Array<File>? = arrayOf(wrappedSaveBackingDir)
                override fun delete(): Boolean = false
                override fun renameTo(dest: File): Boolean = false
            },
        )
        val cr01SafKey = "content://usb.simulated/tree/cr01_batch"
        withHarness(
            safTreeResolverOverride = { key -> if (key == cr01SafKey) wrappedBrokenTree else null },
        ) { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
            harness.vault.upsertProfile(
                SavedConsoleProfile(
                    id = "cr01-owner",
                    label = "CR01 Owner",
                    userId8 = "00000004",
                    accountIdHex16 = "AABBCCDDEEFF0011",
                    psidHex32 = "22".repeat(16),
                    idpsHex32 = "33".repeat(16),
                ),
                makeActive = true,
            )
            controller.openSaveLibrarySafKeyForTest(cr01SafKey)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val cr01Item = controller.session.value.library.items.single()
            controller.toggleLibrarySelection(cr01Item.id, cr01Item.sourceRootKey, cr01Item.scanGeneration)

            // Agora o provedor SAF passa a reportar um filho sem nome/URI durante o espelhamento: deve abortar antes de gravar/apagar!
            injectNamelessNow.set(true)
            controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy }
            assertFalse("Filho SAF sem nome jamais pode ser apagado", namelessDeleted.get())
            assertArrayEquals("Save SAF deve permanecer intacto ao falhar fechado", brokenOrigSfo, File(brokenSaveDir, "PARAM.SFO").readBytes())
            assertTrue("Nenhuma transação deve ser criada antes da validação do espelho", controller.journal.listPending().isEmpty())
        }

        // 4) M-R01: Cursor SAF para imediatamente em maxEntries + 1 (4097) e propaga cancelamento ao CancellationSignal!
        val mr01RootDir = tmp.newFolder("mr01_cursor_root")
        val mr01SafKey = "content://usb.simulated/tree/mr01_huge"
        val rowsFetched = AtomicInteger(0)
        val cursorClosed = AtomicBoolean(false)
        val stallQueryMode = AtomicBoolean(false)
        val queryEnteredLatch = CountDownLatch(1)
        val cancelSignalFiredLatch = CountDownLatch(1)

        withHarness(
            safRootMap = mapOf(mr01SafKey to mr01RootDir),
            safChildrenQueryOpenerOverride = { _, _, _, _, registerCancel ->
                if (stallQueryMode.get()) {
                    registerCancel { cancelSignalFiredLatch.countDown() }
                    queryEnteredLatch.countDown()
                    cancelSignalFiredLatch.await(3, TimeUnit.SECONDS)
                    throw CancellationException("SAF query cancelled via CancellationSignal")
                }
                val dummyChild = SaveToolsController.SafQueriedEntry.fromDocumentFile(
                    DocumentFile.fromFile(mr01RootDir),
                )
                val hugeIter = object : Iterator<SaveToolsController.SafQueriedEntry> {
                    private var idx = 0
                    override fun hasNext(): Boolean {
                        if (idx >= 100_000) return false
                        rowsFetched.incrementAndGet()
                        idx++
                        return true
                    }
                    override fun next(): SaveToolsController.SafQueriedEntry = dummyChild
                }
                hugeIter to Closeable { cursorClosed.set(true) }
            },
        ) { harness ->
            val controller = harness.controller
            controller.openSaveLibrarySafKeyForTest(mr01SafKey)
            awaitCondition { !controller.session.value.library.isScanning }
            assertFalse(controller.session.value.library.isLoaded)
            assertEquals("M-R01: Deve parar exatamente em maxEntries + 1 (4097)", 4_097, rowsFetched.get())
            assertTrue("Cursor SAF deve ser fechado ao abortar por limite", cursorClosed.get())

            // Testa disparo do CancellationSignal ao cancelar scan em andamento:
            stallQueryMode.set(true)
            controller.openSaveLibrarySafKeyForTest(mr01SafKey)
            assertTrue(queryEnteredLatch.await(3, TimeUnit.SECONDS))
            controller.cancelLibraryScan()
            assertTrue("cancelLibraryScan deve acionar o CancellationSignal imediatamente", cancelSignalFiredLatch.await(3, TimeUnit.SECONDS))
            assertFalse(controller.session.value.library.isScanning)
        }

        pfdKeys.clear()
    }

    @Test
    fun wave3cAR01ToggleSelectionGuardsAndSafPfdAppearanceDisappearanceCasingValidation() = runBlocking {
        val sfid = ByteArray(16) { (0x49 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00701" to sfid))

        val safRoot = tmp.newFolder("w3c_ar01_saf_root")
        val safSaveData = File(File(safRoot, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        val saveWithPfd = createSyntheticSaveInDir(
            parent = safSaveData,
            folderName = "BLES00701-WITHPFD",
            title = "Save With PFD",
            subTitle = "Protected",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1122334455667788",
            psid16 = ByteArray(16) { 0x11 },
            keys = pfdKeys,
            mtimeMs = 1_702_000_000_000L,
            includeIcon0 = false,
        )
        val saveWithoutPfd = createSyntheticSaveInDir(
            parent = safSaveData,
            folderName = "NPUB30703-NOPFD",
            title = "Save Without PFD",
            subTitle = "Plain",
            pfdVersion = null,
            copyProtected = true,
            accountIdAscii = null,
            psid16 = null,
            keys = null,
            mtimeMs = 1_702_000_100_000L,
            includeIcon0 = false,
        )

        val slowScanLatch = CountDownLatch(1)
        val releaseScanLatch = CountDownLatch(1)
        val stallScan = AtomicBoolean(false)
        val safKey = "content://usb.simulated/tree/w3c_ar01"

        withHarness(
            safRootMap = mapOf(safKey to safRoot),
            onSafInputOpened = {
                if (stallScan.get()) {
                    slowScanLatch.countDown()
                    releaseScanLatch.await(3, TimeUnit.SECONDS)
                }
            },
        ) { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)

            controller.openSaveLibrarySafKeyForTest(safKey)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val lib1 = controller.session.value.library
            val gen1 = lib1.committedScanGeneration
            val rootKey1 = lib1.sourceRootKey
            val itemPfd = lib1.items.first { it.folderName == "BLES00701-WITHPFD" }
            val itemPlain = lib1.items.first { it.folderName == "NPUB30703-NOPFD" }

            // 1) Rejeita geração obsoleta, raiz divergente e item inexistente.
            controller.toggleLibrarySelection(itemPfd.id, rootKey1, gen1 - 1L)
            controller.toggleLibrarySelection(itemPfd.id, "saf:content://other/root", gen1)
            controller.toggleLibrarySelection("saf:nonexistent", rootKey1, gen1)
            assertTrue("Cliques obsoletos jamais podem selecionar itens", controller.session.value.library.selectedIds.isEmpty())

            // Aceita quando raiz, geração e estado !isScanning coincidem.
            controller.toggleLibrarySelection(itemPfd.id, rootKey1, gen1)
            assertEquals(setOf(itemPfd.id), controller.session.value.library.selectedIds)

            // 2) Rejeita toggleLibrarySelection enquanto library.isScanning == true.
            stallScan.set(true)
            controller.refreshSaveLibrary()
            assertTrue(slowScanLatch.await(3, TimeUnit.SECONDS))
            assertTrue(controller.session.value.library.isScanning)
            controller.toggleLibrarySelection(itemPlain.id, rootKey1, gen1)
            assertEquals(setOf(itemPfd.id), controller.session.value.library.selectedIds)
            stallScan.set(false)
            releaseScanLatch.countDown()
            awaitCondition { !controller.session.value.library.isScanning }

            val lib2 = controller.session.value.library
            val itemPfdGen2 = lib2.items.first { it.folderName == "BLES00701-WITHPFD" }
            val itemPlainGen2 = lib2.items.first { it.folderName == "NPUB30703-NOPFD" }

            // 3) PFD aparece após o scan em pasta escaneada sem PFD -> aborta com FILE_IDENTITY_MISMATCH!
            val plainOrigSfo = File(saveWithoutPfd, "PARAM.SFO").readBytes()
            val injectedPfd = File(saveWithoutPfd, "PARAM.PFD")
            File(saveWithPfd, "PARAM.PFD").copyTo(injectedPfd)
            controller.clearLibrarySelection()
            controller.toggleLibrarySelection(itemPlainGen2.id, lib2.sourceRootKey, lib2.committedScanGeneration)
            controller.batchUnlockCopyLockSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy }
            assertArrayEquals("Save onde PFD surgiu após o scan jamais pode ser modificado como plano", plainOrigSfo, File(saveWithoutPfd, "PARAM.SFO").readBytes())
            controller.openLibrarySave(itemPlainGen2)
            awaitCondition { !controller.session.value.isInspecting }
            assertNull(controller.session.value.openSave)
            assertTrue(injectedPfd.delete())

            // 4) PFD muda de casing (PARAM.PFD -> param.pfd) após o scan -> aborta com FILE_IDENTITY_MISMATCH!
            val upperPfdFile = File(saveWithPfd, "PARAM.PFD")
            val savedPfdBytes = upperPfdFile.readBytes()
            val pfdOrigSfo = File(saveWithPfd, "PARAM.SFO").readBytes()
            val tmpLower = File(saveWithPfd, "param.pfd.tmp")
            assertTrue(upperPfdFile.renameTo(tmpLower))
            val lowerPfdFile = File(saveWithPfd, "param.pfd")
            assertTrue(tmpLower.renameTo(lowerPfdFile))
            if (lowerPfdFile.name == "param.pfd" && saveWithPfd.list()?.contains("PARAM.PFD") == false) {
                controller.openLibrarySave(itemPfdGen2)
                awaitCondition { !controller.session.value.isInspecting }
                assertNull("Mudança de casing PARAM.PFD -> param.pfd deve falhar em identidade", controller.session.value.openSave)
                controller.clearLibrarySelection()
                controller.toggleLibrarySelection(itemPfdGen2.id, lib2.sourceRootKey, lib2.committedScanGeneration)
                controller.batchUnlockCopyLockSelectedLibrarySaves(requireConfirmation = false)
                awaitCondition { !controller.session.value.isBusy }
                assertArrayEquals(pfdOrigSfo, File(saveWithPfd, "PARAM.SFO").readBytes())
            }

            // 5) PFD desaparece após o scan em pasta escaneada com PFD -> aborta com FILE_IDENTITY_MISMATCH!
            assertTrue(lowerPfdFile.delete())
            controller.openLibrarySave(itemPfdGen2)
            awaitCondition { !controller.session.value.isInspecting }
            assertNull("Desaparecimento de PFD deve falhar em identidade", controller.session.value.openSave)
            upperPfdFile.writeBytes(savedPfdBytes)
        }
        pfdKeys.clear()
    }

    @Test
    fun wave3cAR06Direct89CharSafFolderWithoutSavedataDirectoryExportsToUsbUntruncated() = runBlocking {
        val decoy72 = "BLES00701_" + "L".repeat(62)
        val exact89Name = decoy72 + "_DIRECT_SAF_89_OK"
        assertEquals(72, decoy72.length)
        assertEquals(89, exact89Name.length)

        val safDirectParent = tmp.newFolder("w3c_ar06_saf_direct")
        val safFolder89 = File(safDirectParent, exact89Name).apply { mkdirs() }
        // Constrói PARAM.SFO SEM campo SAVEDATA_DIRECTORY!
        File(safFolder89, "PARAM.SFO").writeBytes(
            buildSyntheticSfoBytesWithoutSavedataDir(title = "Direct 89 No SFO Dir"),
        )
        val payloadBytes = "payload-89-untruncated-direct-saf".encodeToByteArray()
        File(safFolder89, "SAVEDATA.DAT").writeBytes(payloadBytes)

        val usbBackingRoot = tmp.newFolder("w3c_ar06_usb_target")
        val usbSaveDataDir = File(File(usbBackingRoot, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        val decoyUsbDir = File(usbSaveDataDir, decoy72).apply { mkdirs() }
        val decoyMarkerBytes = "decoy-72-must-not-collide".encodeToByteArray()
        File(decoyUsbDir, "PARAM.SFO").writeBytes(decoyMarkerBytes)

        val directSaf89Key = "content://usb.simulated/tree/direct_89_save"
        val usbDestKey = "content://usb.simulated/tree/usb_dest_89"

        withHarness(
            safRootMap = mapOf(
                directSaf89Key to safFolder89,
                usbDestKey to usbBackingRoot,
            ),
        ) { harness ->
            val controller = harness.controller

            controller.openSafTreeKeyForTest(directSaf89Key)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }
            val opened = controller.session.value.openSave!!
            assertTrue(opened.isTemporaryStaging)
            assertEquals("Cache local temporário usa nome encurtado (72 chars)", 72, opened.workingDir!!.name.length)
            assertEquals("Segmento original de 89 chars deve ser preservado sem truncar", exact89Name, opened.originalSourceFolderName)
            assertTrue(opened.sfoSummary?.savedataDirectory.orEmpty().isBlank())

            controller.exportOpenSaveToUsbSafKeyForTest(usbDestKey)
            awaitCondition { !controller.session.value.isBusy }
            assertNull("Exportação de 89 chars jamais pode colidir com pasta decoy de 72 chars", controller.session.value.pendingConfirmation)
            assertArrayEquals(decoyMarkerBytes, File(decoyUsbDir, "PARAM.SFO").readBytes())

            val exported89Dir = File(usbSaveDataDir, exact89Name)
            assertTrue("Pasta exportada no USB deve manter todos os 89 caracteres sem truncamento", exported89Dir.isDirectory)
            assertArrayEquals(payloadBytes, File(exported89Dir, "SAVEDATA.DAT").readBytes())
        }
    }

    @Test
    fun wave3cMR01CancelLibraryScanAndEndSessionCancelPostBatchRefreshImmediatelyWithoutDeadlock() = runBlocking {
        val safRoot = tmp.newFolder("w3c_mr01_post_batch")
        val safSaveData = File(File(safRoot, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        val plainSave = createSyntheticSaveInDir(
            parent = safSaveData,
            folderName = "NPUB30703-REFRESH",
            title = "Post Batch Refresh Save",
            subTitle = "MR01",
            pfdVersion = null,
            copyProtected = true,
            accountIdAscii = null,
            psid16 = null,
            keys = null,
            mtimeMs = 1_702_100_000_000L,
            includeIcon0 = false,
        )

        val safKey = "content://usb.simulated/tree/w3c_mr01"
        val stallRefreshArmed = AtomicBoolean(false)
        val refreshEnteredLatch1 = CountDownLatch(1)
        val refreshCancelFiredLatch1 = CountDownLatch(1)
        val refreshEnteredLatch2 = CountDownLatch(1)
        val refreshCancelFiredLatch2 = CountDownLatch(1)
        val phase = AtomicInteger(0) // 1 = cancelLibraryScan, 2 = endSession
        val controllerRef = AtomicReference<SaveToolsController?>(null)

        withHarness(
            safRootMap = mapOf(safKey to safRoot),
            safChildrenQueryOpenerOverride = { ctx, _, dir, _, registerCancel ->
                val sfoFile = File(plainSave, "PARAM.SFO")
                if (stallRefreshArmed.get() &&
                    controllerRef.get()?.session?.value?.library?.isScanning == true &&
                    sfoFile.isFile &&
                    !SaveSfoDocument.parse(sfoFile.readBytes()).isCopyProtected &&
                    stallRefreshArmed.compareAndSet(true, false)
                ) {
                    val currentPhase = phase.get()
                    if (currentPhase == 1) {
                        registerCancel { refreshCancelFiredLatch1.countDown() }
                        refreshEnteredLatch1.countDown()
                        refreshCancelFiredLatch1.await(3, TimeUnit.SECONDS)
                        throw CancellationException("Post-batch refresh cancelled by cancelLibraryScan")
                    } else if (currentPhase == 2) {
                        registerCancel { refreshCancelFiredLatch2.countDown() }
                        refreshEnteredLatch2.countDown()
                        refreshCancelFiredLatch2.await(3, TimeUnit.SECONDS)
                        throw CancellationException("Post-batch refresh cancelled by endSession")
                    }
                }
                val children = dir.listFiles().map { SaveToolsController.SafQueriedEntry.fromDocumentFile(it, ctx) }
                children.iterator() to Closeable {}
            },
        ) { harness ->
            val controller = harness.controller
            controllerRef.set(controller)

            controller.openSaveLibrarySafKeyForTest(safKey)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val lib = controller.session.value.library
            val item = lib.items.single()
            controller.toggleLibrarySelection(item.id, lib.sourceRootKey, lib.committedScanGeneration)

            // 1) cancelLibraryScan() durante o refresh pós-batch: aciona CancellationSignal imediatamente sem deadlock em isBusy!
            phase.set(1)
            stallRefreshArmed.set(true)
            controller.batchUnlockCopyLockSelectedLibrarySaves(requireConfirmation = false)
            assertTrue("Refresh pós-batch deve entrar na query SAF", refreshEnteredLatch1.await(3, TimeUnit.SECONDS))
            assertTrue("isScanning deve estar true durante o refresh pós-batch", controller.session.value.library.isScanning)
            controller.cancelLibraryScan()
            assertTrue(
                "cancelLibraryScan deve cancelar imediatamente o CancellationSignal do refresh pós-batch",
                refreshCancelFiredLatch1.await(3, TimeUnit.SECONDS),
            )
            assertFalse(controller.session.value.library.isScanning)
            awaitCondition { !controller.session.value.isBusy }
            assertFalse("Mutação do batch já concluída permanece salva em disco", SaveSfoDocument.parse(File(plainSave, "PARAM.SFO").readBytes()).isCopyProtected)

            // 2) Re-escaneia normalmente e testa endSession() durante o refresh pós-batch:
            stallRefreshArmed.set(false)
            File(plainSave, "PARAM.SFO").writeBytes(
                buildSyntheticSfoBytes("NPUB30703-REFRESH", "Post Batch Refresh Save", copyProtected = true),
            )
            controller.refreshSaveLibrary()
            awaitCondition { !controller.session.value.library.isScanning && controller.session.value.library.items.single().isCopyProtected }
            val lib2 = controller.session.value.library
            val item2 = lib2.items.single()
            if (item2.id !in lib2.selectedIds) {
                controller.toggleLibrarySelection(item2.id, lib2.sourceRootKey, lib2.committedScanGeneration)
            }
            assertTrue(item2.id in controller.session.value.library.selectedIds)

            phase.set(2)
            stallRefreshArmed.set(true)
            controller.batchUnlockCopyLockSelectedLibrarySaves(requireConfirmation = false)
            assertTrue(refreshEnteredLatch2.await(3, TimeUnit.SECONDS))
            controller.endSession()
            assertTrue(
                "endSession deve cancelar imediatamente o CancellationSignal do refresh pós-batch",
                refreshCancelFiredLatch2.await(3, TimeUnit.SECONDS),
            )
            assertFalse(controller.session.value.library.isScanning)
            awaitCondition { !controller.session.value.isBusy }
        }
    }

    @Test
    fun wave3cNovoM01HomonymousSafFoldersProduceDistinctIdsAndExactUriTargeting() = runBlocking {
        val sfid = ByteArray(16) { (0x61 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00701" to sfid))
        val sharedFolderName = "BLES00701-HOMONYM"

        val safTreeDummyRoot = tmp.newFolder("w3c_m01_root")
        val safPsDir = File(safTreeDummyRoot, consoleRootFolderName).apply { mkdirs() }
        val safSaveDataDir = File(safPsDir, "SAVEDATA").apply { mkdirs() }

        val alphaContainer = tmp.newFolder("w3c_m01_alpha_backing")
        val alphaSaveDir = createSyntheticSaveInDir(
            parent = alphaContainer,
            folderName = sharedFolderName,
            title = "Homonym Save Alpha",
            subTitle = "Alpha",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1111111111111111",
            psid16 = ByteArray(16) { 0x11 },
            keys = pfdKeys,
            mtimeMs = 1_702_200_000_000L,
            includeIcon0 = false,
        )
        val bravoContainer = tmp.newFolder("w3c_m01_bravo_backing")
        val bravoSaveDir = createSyntheticSaveInDir(
            parent = bravoContainer,
            folderName = sharedFolderName,
            title = "Homonym Save Bravo",
            subTitle = "Bravo",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "2222222222222222",
            psid16 = ByteArray(16) { 0x22 },
            keys = pfdKeys,
            mtimeMs = 1_702_200_100_000L,
            includeIcon0 = false,
        )

        val alphaBeforeSfo = File(alphaSaveDir, "PARAM.SFO").readBytes()
        val safKey = "content://usb.simulated/tree/w3c_homonym"
        val uriAlpha = "$safKey/document/doc_homonym_alpha"
        val uriBravo = "$safKey/document/doc_homonym_bravo"

        val rootRawDoc = DocumentFile.fromFile(safTreeDummyRoot)
        val psRawDoc = DocumentFile.fromFile(safPsDir)
        val saveDataRawDoc = DocumentFile.fromFile(safSaveDataDir)
        val alphaRawDoc = DocumentFile.fromFile(alphaSaveDir)
        val bravoRawDoc = DocumentFile.fromFile(bravoSaveDir)

        withHarness(
            safTreeResolverOverride = { key -> if (key == safKey) rootRawDoc else null },
            safChildrenQueryOpenerOverride = { ctx, _, dir, _, _ ->
                val entries: List<SaveToolsController.SafQueriedEntry> = when {
                    dir === rootRawDoc || dir.name == safTreeDummyRoot.name -> listOf(
                        SaveToolsController.SafQueriedEntry.fromDocumentFile(
                            doc = psRawDoc,
                            context = ctx,
                            documentUriString = "$safKey/document/ps_dir",
                        ),
                    )
                    dir === psRawDoc || dir.name == consoleRootFolderName -> listOf(
                        SaveToolsController.SafQueriedEntry.fromDocumentFile(
                            doc = saveDataRawDoc,
                            context = ctx,
                            documentUriString = "$safKey/document/savedata_dir",
                        ),
                    )
                    dir === saveDataRawDoc || dir.name == "SAVEDATA" -> listOf(
                        SaveToolsController.SafQueriedEntry.fromDocumentFile(
                            doc = alphaRawDoc,
                            context = ctx,
                            documentUriString = uriAlpha,
                        ),
                        SaveToolsController.SafQueriedEntry.fromDocumentFile(
                            doc = bravoRawDoc,
                            context = ctx,
                            documentUriString = uriBravo,
                        ),
                    )
                    dir === alphaRawDoc -> alphaSaveDir.listFiles().orEmpty().mapIndexed { i, f ->
                        SaveToolsController.SafQueriedEntry.fromDocumentFile(
                            doc = DocumentFile.fromFile(f),
                            context = ctx,
                            documentUriString = "$uriAlpha/child_$i",
                        )
                    }
                    dir === bravoRawDoc -> bravoSaveDir.listFiles().orEmpty().mapIndexed { i, f ->
                        SaveToolsController.SafQueriedEntry.fromDocumentFile(
                            doc = DocumentFile.fromFile(f),
                            context = ctx,
                            documentUriString = "$uriBravo/child_$i",
                        )
                    }
                    else -> dir.listFiles().mapIndexed { i, f ->
                        SaveToolsController.SafQueriedEntry.fromDocumentFile(
                            doc = f,
                            context = ctx,
                            documentUriString = "$safKey/document/other_${dir.hashCode()}_$i",
                        )
                    }
                }
                entries.iterator() to Closeable {}
            },
        ) { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
            harness.vault.upsertProfile(
                SavedConsoleProfile(
                    id = "homonym-owner",
                    label = "Homonym Owner",
                    userId8 = "00000009",
                    accountIdHex16 = "CAFEBABE87654321",
                    psidHex32 = "77".repeat(16),
                    idpsHex32 = "88".repeat(16),
                ),
                makeActive = true,
            )

            controller.openSaveLibrarySafKeyForTest(safKey)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val lib = controller.session.value.library
            assertEquals(2, lib.items.size)

            val itemAlpha = lib.items.first { it.title == "Homonym Save Alpha" }
            val itemBravo = lib.items.first { it.title == "Homonym Save Bravo" }
            assertEquals(sharedFolderName, itemAlpha.folderName)
            assertEquals(sharedFolderName, itemBravo.folderName)
            assertEquals(uriAlpha, itemAlpha.documentUriString)
            assertEquals(uriBravo, itemBravo.documentUriString)
            assertFalse("Pastas SAF homônimas devem ter itemIds distintos: ${itemAlpha.id} vs ${itemBravo.id}", itemAlpha.id == itemBravo.id)

            // 1) Abrir itemBravo deve inspecionar exatamente Bravo (nunca Alpha).
            controller.openLibrarySave(itemBravo)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }
            assertEquals("Homonym Save Bravo", controller.session.value.openSave?.displayName)
            controller.closeOpenSave()

            // 2) Adulterar documentUriString (ausente ou incorreto) deve recusar ambiguidade!
            controller.openLibrarySave(itemBravo.copy(documentUriString = null))
            awaitCondition { !controller.session.value.isInspecting }
            assertNull(controller.session.value.openSave)

            controller.openLibrarySave(itemBravo.copy(documentUriString = "$safKey/document/nonexistent"))
            awaitCondition { !controller.session.value.isInspecting }
            assertNull(controller.session.value.openSave)

            // 3) Reassinar apenas itemBravo altera SOMENTE bravoSaveDir e preserva alphaSaveDir intacto!
            controller.toggleLibrarySelection(itemBravo.id, lib.sourceRootKey, lib.committedScanGeneration)
            controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy && !controller.session.value.library.isScanning }

            assertArrayEquals(
                "Pasta homônima Alpha não selecionada jamais pode ser modificada",
                alphaBeforeSfo,
                File(alphaSaveDir, "PARAM.SFO").readBytes(),
            )
            val bravoAfterSfo = SaveSfoDocument.parse(File(bravoSaveDir, "PARAM.SFO").readBytes())
            assertEquals("CAFEBABE87654321", bravoAfterSfo.accountIdAsciiHex?.uppercase(Locale.ROOT))
            val verifyBravoKeys = syntheticPfdKeys(
                secureIds = mapOf("BLES00701" to sfid),
                consoleId16 = ByteArray(16) { 0x88.toByte() },
            )
            assertTrue(SavePfdEngine.verifyDirectory(bravoSaveDir, verifyBravoKeys).isFullyVerified)
            verifyBravoKeys.clear()
        }
        pfdKeys.clear()
    }

    @Test
    fun wave3cNovoB01AndCR01TempStagingCleanupAndBatchMidSubtreeCursorFailureZeroDeletions() = runBlocking {
        val sfid = ByteArray(16) { (0x25 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00701" to sfid))

        val safRoot = tmp.newFolder("w3c_b01_saf_root")
        val safSaveData = File(File(safRoot, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        val save1 = createSyntheticSaveInDir(
            parent = safSaveData,
            folderName = "BLES00701-SAVE1",
            title = "Staging Save One",
            subTitle = "One",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1111222233334444",
            psid16 = ByteArray(16) { 0x11 },
            keys = pfdKeys,
            mtimeMs = 1_702_300_000_000L,
            includeIcon0 = false,
        )
        val subAux1 = File(save1, "SUB_AUX").apply { mkdirs() }
        File(subAux1, "NESTED.BIN").writeText("nested-payload")

        val save2 = createSyntheticSaveInDir(
            parent = safSaveData,
            folderName = "BLES00701-SAVE2",
            title = "Staging Save Two",
            subTitle = "Two",
            pfdVersion = null,
            copyProtected = false,
            accountIdAscii = null,
            psid16 = null,
            keys = null,
            mtimeMs = 1_702_300_100_000L,
            includeIcon0 = false,
        )

        val localStandaloneDir = createSyntheticSaveInDir(
            parent = tmp.newFolder("w3c_b01_local"),
            folderName = "BLES00701-LOCAL",
            title = "Local Standalone Save",
            subTitle = "Local",
            pfdVersion = null,
            copyProtected = false,
            accountIdAscii = null,
            psid16 = null,
            keys = null,
            mtimeMs = 1_702_300_200_000L,
            includeIcon0 = false,
        )

        val failOpenDataStream = AtomicBoolean(false)
        val failSubAuxCursorWithExtraError = AtomicBoolean(false)
        val safKeyLib = "content://usb.simulated/tree/w3c_b01_lib"
        val safKeyDirect1 = "content://usb.simulated/tree/w3c_b01_direct1"

        withHarness(
            safRootMap = mapOf(safKeyLib to safRoot, safKeyDirect1 to save1),
            onSafInputOpened = { doc ->
                if (failOpenDataStream.get() && doc.name == "SAVEDATA.DAT") {
                    throw IOException("Simulated SAF stream failure mid-open")
                }
            },
            safChildrenQueryOpenerOverride = { ctx, _, dir, _, _ ->
                val children = dir.listFiles()
                val cursor = Proxy.newProxyInstance(
                    Cursor::class.java.classLoader,
                    arrayOf(Cursor::class.java),
                ) { _, method, args ->
                    when (method.name) {
                        "moveToNext" -> false
                        "isNull" -> true
                        "close" -> null
                        "isClosed" -> false
                        "getExtras" -> null
                        else -> when (method.returnType) {
                            java.lang.Boolean.TYPE -> false
                            java.lang.Integer.TYPE -> 0
                            java.lang.Long.TYPE -> 0L
                            else -> null
                        }
                    }
                } as Cursor
                if (failSubAuxCursorWithExtraError.get() && dir.name == "SUB_AUX") {
                    SaveToolsController.openSafChildrenIteratorFromCursor(
                        cursor = cursor,
                        context = ctx,
                        readExtraError = { "Provider mid-subtree cursor error" },
                    )
                } else {
                    children.map { SaveToolsController.SafQueriedEntry.fromDocumentFile(it, ctx) }.iterator() to Closeable {}
                }
            },
        ) { harness ->
            val controller = harness.controller
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
            harness.vault.upsertProfile(
                SavedConsoleProfile(
                    id = "b01-owner",
                    label = "B01 Owner",
                    userId8 = "00000005",
                    accountIdHex16 = "1122334455667788",
                    psidHex32 = "33".repeat(16),
                    idpsHex32 = "44".repeat(16),
                ),
                makeActive = true,
            )

            val safOpenCache = File(harness.cacheDir, "savetools/saf_open")

            // 1) NOVO-B01: Limpeza ao fechar (closeOpenSave).
            controller.openSafTreeKeyForTest(safKeyDirect1)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }
            val tempDir1 = controller.activeInspectionTempDirForTest()
            assertNotNull(tempDir1)
            assertTrue(tempDir1!!.isDirectory)
            assertEquals(1, safOpenCache.listFiles().orEmpty().size)

            controller.closeOpenSave()
            assertFalse("closeOpenSave deve apagar o diretório temporário imediatamente", tempDir1.exists())
            assertTrue(safOpenCache.listFiles().orEmpty().isEmpty())

            // 2) NOVO-B01: Limpeza ao substituir (SAF #1 -> SAF #2 -> Local) e em endSession().
            controller.openSaveLibrarySafKeyForTest(safKeyLib)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val lib = controller.session.value.library
            val item1 = lib.items.first { it.folderName == "BLES00701-SAVE1" }
            val item2 = lib.items.first { it.folderName == "BLES00701-SAVE2" }

            controller.openLibrarySave(item1)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }
            val tempFromItem1 = controller.activeInspectionTempDirForTest()!!
            assertTrue(tempFromItem1.isDirectory)

            controller.openLibrarySave(item2)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave?.displayName == "Staging Save Two" }
            val tempFromItem2 = controller.activeInspectionTempDirForTest()!!
            assertFalse("Abrir novo save SAF deve apagar o temp dir da sessão anterior", tempFromItem1.exists())
            assertTrue(tempFromItem2.isDirectory)
            assertEquals(1, safOpenCache.listFiles().orEmpty().size)

            controller.openLocalSaveFolder(localStandaloneDir)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave?.displayName == "Local Standalone Save" }
            assertFalse("Abrir pasta local deve apagar o temp dir da sessão SAF anterior", tempFromItem2.exists())
            assertNull(controller.activeInspectionTempDirForTest())
            assertTrue(safOpenCache.listFiles().orEmpty().isEmpty())

            controller.openSafTreeKeyForTest(safKeyDirect1)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }
            val tempBeforeEnd = controller.activeInspectionTempDirForTest()!!
            assertTrue(tempBeforeEnd.isDirectory)
            controller.endSession()
            assertFalse("endSession() deve apagar o diretório temporário ativo", tempBeforeEnd.exists())
            assertTrue(safOpenCache.listFiles().orEmpty().isEmpty())

            // 3) NOVO-B01: Falha no meio da abertura/staging SAF apaga o diretório temporário parcial no finally!
            failOpenDataStream.set(true)
            controller.openSafTreeKeyForTest(safKeyDirect1)
            awaitCondition { !controller.session.value.isInspecting }
            assertNull(controller.session.value.openSave)
            assertTrue("Falha em openSafTree deve remover staging parcial no finally", safOpenCache.listFiles().orEmpty().isEmpty())

            controller.openSaveLibrarySafKeyForTest(safKeyLib)
            awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
            val freshLib = controller.session.value.library
            val freshItem1 = freshLib.items.first { it.folderName == "BLES00701-SAVE1" }
            controller.openLibrarySave(freshItem1)
            awaitCondition { !controller.session.value.isInspecting }
            assertNull(controller.session.value.openSave)
            assertTrue("Falha em openLibrarySave deve remover staging parcial no finally", safOpenCache.listFiles().orEmpty().isEmpty())
            failOpenDataStream.set(false)

            // 4) C-R01 end-to-end: EXTRA_ERROR em subpasta durante batchResignSelectedLibrarySaves aborta sem apagar nada!
            val save1SfoBefore = File(save1, "PARAM.SFO").readBytes()
            failSubAuxCursorWithExtraError.set(true)
            controller.toggleLibrarySelection(freshItem1.id, freshLib.sourceRootKey, freshLib.committedScanGeneration)
            controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
            awaitCondition { !controller.session.value.isBusy }
            assertArrayEquals(save1SfoBefore, File(save1, "PARAM.SFO").readBytes())
            assertTrue("Subpasta SUB_AUX/NESTED.BIN deve permanecer intacta", File(subAux1, "NESTED.BIN").isFile)
            assertTrue(controller.journal.listPending().isEmpty())
        }
        pfdKeys.clear()
    }

    @Test
    fun wave4cM401FtpRecursiveGlobal4096EntryBudgetRejectsMultiSubfolderOverflowEarly() = runBlocking {
        val baseRemoteSave = "/dev_hdd0/home/00000001/savedata/BLES00999-HUGE"
        val existingDirs = LinkedHashSet<String>().apply {
            add("/dev_hdd0")
            add("/dev_hdd0/home")
            add("/dev_hdd0/home/00000001")
            add("/dev_hdd0/home/00000001/savedata")
            add(baseRemoteSave)
        }
        val storedFiles = ConcurrentHashMap<String, ByteArray>()
        // 3 subpastas (5 + 5 + 4.090 = 4.100 arquivos + 3 diretórios = 4.103 entradas > 4.096),
        // cada diretório isoladamente < 4.096, evitando 4.000 transferências TCP sequenciais no teste.
        val subfolderFileCounts = listOf("SUB_00" to 5, "SUB_01" to 5, "SUB_02" to 4_090)
        for ((subIdx, spec) in subfolderFileCounts.withIndex()) {
            val (subName, count) = spec
            val subPath = "$baseRemoteSave/$subName"
            existingDirs += subPath
            for (fileIdx in 0 until count) {
                val fileName = String.format(Locale.US, "ITEM_%04d.BIN", fileIdx)
                storedFiles["$subPath/$fileName"] = byteArrayOf(subIdx.toByte(), fileIdx.toByte())
            }
        }

        FakeLoopbackFtpServer(
            existingDirs = existingDirs.toMutableSet(),
        ).apply {
            this.storedFiles.putAll(storedFiles)
        }.use { server ->
            withHarness(ftpPortOverride = server.port) { harness ->
                val controller = harness.controller
                val cfg = FtpTargetConfig(host = "127.0.0.1", port = server.port)
                val directDest = File(tmp.newFolder("w4c_m401_direct"), "BLES00999-HUGE")

                // 1) Chamada recursiva direta: estoura exatamente em SUB_02 com SIZE_LIMIT_EXCEEDED antes de mkdirs()/RETR em SUB_02!
                val budget = AtomicInteger(SaveToolsController.MAX_SAVE_TREE_ENTRIES)
                try {
                    controller.downloadRemoteSaveDirectoryRecursive(
                        cfg = cfg,
                        remoteDirPath = baseRemoteSave,
                        localDestDir = directDest,
                        cancel = SaveCancellationToken { false },
                        entryBudget = budget,
                    )
                    fail("Árvore FTP recursiva > 4.096 entradas deveria lançar SIZE_LIMIT_EXCEEDED")
                } catch (err: SaveKitException) {
                    assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
                }
                assertTrue("Orçamento global deve ter esgotado (< 0)", budget.get() < 0)
                assertFalse(
                    "Subpasta que excedeu o orçamento global (SUB_02) não deve ter sido criada nem baixada",
                    File(directDest, "SUB_02").exists(),
                )
                assertTrue(
                    "Subpastas anteriores ao estouro (SUB_00/SUB_01) devem registrar caminhos RETR resolvidos",
                    server.retrievedResolvedPaths.any { it.startsWith("$baseRemoteSave/SUB_00/") } &&
                        server.retrievedResolvedPaths.any { it.startsWith("$baseRemoteSave/SUB_01/") },
                )
                assertTrue(
                    "Nenhum RETR deve ocorrer para SUB_02 após estourar o orçamento",
                    server.retrievedResolvedPaths.none { it.startsWith("$baseRemoteSave/SUB_02/") },
                )

                // 2) Ponta a ponta via downloadAndOpenRemoteSave: falha limpa sem deixar diretório órfão em EXPORTED!
                val events = CopyOnWriteArrayList<SaveToolsEvent>()
                val collectJob = launch { controller.events.collect { events += it } }
                try {
                    val console = ConsoleProfile(id = "c-m401", name = "Console", host = "127.0.0.1", port = 8080)
                    controller.downloadAndOpenRemoteSave(
                        activeConsole = console,
                        entry = RemoteSaveEntry(
                            userId8 = "00000001",
                            category = RemoteSaveCategory.CONSOLE,
                            folderName = "BLES00999-HUGE",
                            remotePath = baseRemoteSave,
                        ),
                    )
                    awaitCondition { !controller.session.value.isBusy }
                    assertNull(controller.session.value.openSave)
                    val exportedDir = controller.defaultSubdir(SaveToolsSubdir.EXPORTED)
                    assertTrue(
                        "Diretório temporário FTP_* em EXPORTED deve ser limpo quando o download falha por limite",
                        exportedDir.listFiles().orEmpty().none { it.name.startsWith("FTP_") },
                    )
                    assertTrue(events.any { it is SaveToolsEvent.ShowSnackbar })
                } finally {
                    collectJob.cancel()
                }
            }
        }
    }

    @Test
    fun wave4cM402SafFixedLengthTempAndBackupNamesPromote236And240And255ByteUtf8Filenames() = runBlocking {
        fun buildExactUtf8Filename(targetBytes: Int, suffix: String): String {
            // Prefixo multibyte: "é"(2B) + "ã"(2B) + "🎮"(4B) = 8 bytes UTF-8!
            val multiPrefix = "éã🎮_"
            val prefixBytes = multiPrefix.toByteArray(Charsets.UTF_8).size
            val suffixBytes = suffix.toByteArray(Charsets.UTF_8).size
            val fillLen = targetBytes - prefixBytes - suffixBytes
            assertTrue("targetBytes inválido: $targetBytes", fillLen > 0)
            val built = multiPrefix + "a".repeat(fillLen) + suffix
            assertEquals(targetBytes, built.toByteArray(Charsets.UTF_8).size)
            return built
        }

        val name236 = buildExactUtf8Filename(236, "_236.bin")
        val name240 = buildExactUtf8Filename(240, "_240.bin")
        val name255 = buildExactUtf8Filename(255, "_255.bin")
        val name256 = buildExactUtf8Filename(256, "_256.bin")

        val safUsbRoot = tmp.newFolder("w4c_m402_usb")
        val safKey = "content://usb.simulated/tree/w4c_m402_usb"
        val observedSafSegmentNames = CopyOnWriteArrayList<String>()

        fun enforce255ByteCapAndRecord(segment: String) {
            val utf8Len = segment.toByteArray(Charsets.UTF_8).size
            observedSafSegmentNames += segment
            if (utf8Len > 255) {
                throw IOException("FAT32/SAF segment exceeded 255 UTF-8 bytes ($utf8Len): $segment")
            }
        }

        withHarness(
            safRootMap = mapOf(safKey to safUsbRoot),
            safFileCreatorOverride = { dir, exactName, rawParent ->
                enforce255ByteCapAndRecord(exactName)
                val target = SavePathSafety.resolve(rawParent, exactName)
                Files.newOutputStream(
                    target.toPath(),
                    java.nio.file.StandardOpenOption.CREATE_NEW,
                    java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS,
                ).close()
                dir.findFile(exactName)
            },
            safDocRenamerOverride = { doc, newName ->
                enforce255ByteCapAndRecord(newName)
                doc.renameTo(newName)
            },
        ) { harness ->
            val controller = harness.controller
            val localSaveDir = File(tmp.newFolder("w4c_m402_local"), "BLES00777-LONG").apply { mkdirs() }
            File(localSaveDir, "PARAM.SFO").writeBytes(buildSyntheticSfoBytesWithoutSavedataDir("UTF8 Long Filename Save"))
            val v1Bytes236 = ByteArray(96) { (0x11 + it).toByte() }
            val v1Bytes240 = ByteArray(112) { (0x22 + it).toByte() }
            val v1Bytes255 = ByteArray(128) { (0x33 + it).toByte() }
            File(localSaveDir, name236).writeBytes(v1Bytes236)
            File(localSaveDir, name240).writeBytes(v1Bytes240)
            File(localSaveDir, name255).writeBytes(v1Bytes255)

            // 1) Exportação inicial para USB SAF com arquivos de 236, 240 e 255 bytes UTF-8:
            controller.openLocalSaveFolder(localSaveDir)
            awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }
            controller.exportOpenSaveToUsbSafKeyForTest(safKey)
            awaitCondition { !controller.session.value.isBusy }

            val exportedSaveDir = File(File(File(safUsbRoot, consoleRootFolderName), "SAVEDATA"), "BLES00777-LONG")
            assertArrayEquals(v1Bytes236, File(exportedSaveDir, name236).readBytes())
            assertArrayEquals(v1Bytes240, File(exportedSaveDir, name240).readBytes())
            assertArrayEquals(v1Bytes255, File(exportedSaveDir, name255).readBytes())

            // 2) Sobrescrita com backup (.cdk_bak_<hex> + .cdk_tmp_<hex> -> promoção exata) dos mesmos nomes de 236/240/255B:
            val v2Bytes236 = ByteArray(96) { (0x51 + it).toByte() }
            val v2Bytes240 = ByteArray(112) { (0x62 + it).toByte() }
            val v2Bytes255 = ByteArray(128) { (0x73 + it).toByte() }
            File(localSaveDir, name236).writeBytes(v2Bytes236)
            File(localSaveDir, name240).writeBytes(v2Bytes240)
            File(localSaveDir, name255).writeBytes(v2Bytes255)

            val safDestDoc = DocumentFile.fromFile(exportedSaveDir)
            controller.writeLocalFileToSafDir(File(localSaveDir, name236), safDestDoc, name236)
            controller.writeLocalFileToSafDir(File(localSaveDir, name240), safDestDoc, name240)
            controller.writeLocalFileToSafDir(File(localSaveDir, name255), safDestDoc, name255)

            assertArrayEquals(v2Bytes236, File(exportedSaveDir, name236).readBytes())
            assertArrayEquals(v2Bytes240, File(exportedSaveDir, name240).readBytes())
            assertArrayEquals(v2Bytes255, File(exportedSaveDir, name255).readBytes())
            assertTrue(exportedSaveDir.listFiles().orEmpty().none { it.name.startsWith(".cdk_") })

            val tmpSegments = observedSafSegmentNames.filter { it.startsWith(".cdk_tmp_") }
            val bakSegments = observedSafSegmentNames.filter { it.startsWith(".cdk_bak_") }
            assertTrue("Deve ter criado temporários .cdk_tmp_", tmpSegments.size >= 6)
            assertTrue("Deve ter criado backups .cdk_bak_ na sobrescrita", bakSegments.size >= 3)
            for (seg in tmpSegments) {
                assertEquals("Temporário .cdk_tmp_ deve ter exatamente 25 bytes UTF-8: $seg", 25, seg.toByteArray(Charsets.UTF_8).size)
                val hex = seg.removePrefix(".cdk_tmp_")
                assertEquals(16, hex.length)
                assertTrue(hex.all { it in '0'..'9' || it in 'a'..'f' })
            }
            for (seg in bakSegments) {
                assertEquals("Backup .cdk_bak_ deve ter exatamente 25 bytes UTF-8: $seg", 25, seg.toByteArray(Charsets.UTF_8).size)
                val hex = seg.removePrefix(".cdk_bak_")
                assertEquals(16, hex.length)
                assertTrue(hex.all { it in '0'..'9' || it in 'a'..'f' })
            }
            assertTrue(observedSafSegmentNames.all { it.toByteArray(Charsets.UTF_8).size <= 255 })

            // 3) Nome com 256 bytes UTF-8 deve ser barrado com SIZE_LIMIT_EXCEEDED antes de criar qualquer arquivo no SAF!
            val tooLongLocal = File(tmp.newFolder("w4c_m402_256"), "src.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            try {
                controller.writeLocalFileToSafDir(tooLongLocal, safDestDoc, name256)
                fail("Nome de 256 bytes UTF-8 deveria lançar SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }
        }
    }

    @Test
    fun wave4cM403EndSessionDuringBatchWriteSkipsPostBatchLibraryRefreshAndPublish() = runBlocking {
        val sfid = ByteArray(16) { (0x41 + it).toByte() }
        val pfdKeys = syntheticPfdKeys(mapOf("BLES00701" to sfid))

        val safRoot = tmp.newFolder("w4c_m403_saf")
        val safSaveData = File(File(safRoot, consoleRootFolderName), "SAVEDATA").apply { mkdirs() }
        val saveDir = createSyntheticSaveInDir(
            parent = safSaveData,
            folderName = "BLES00701-SAVE",
            title = "M403 In-Flight Batch Save",
            subTitle = "Slot 1",
            pfdVersion = 4,
            copyProtected = true,
            accountIdAscii = "1122334455667788",
            psid16 = ByteArray(16) { 0x42 },
            keys = pfdKeys,
            mtimeMs = 1_703_000_000_000L,
            includeIcon0 = false,
        )
        val safKey = "content://usb.simulated/tree/w4c_m403"
        val enteredDiskWrite = CountDownLatch(1)
        val releaseDiskWrite = CountDownLatch(1)
        val interceptPromoteOnce = AtomicBoolean(true)
        val countLibraryQueriesAfterEndSession = AtomicBoolean(false)
        val postEndSessionLibraryScanQueries = AtomicInteger(0)

        withHarness(
            safRootMap = mapOf(safKey to safRoot),
            safDocRenamerOverride = { doc, newName ->
                if (newName == "SAVEDATA.DAT" && interceptPromoteOnce.compareAndSet(true, false)) {
                    enteredDiskWrite.countDown()
                    assertTrue(releaseDiskWrite.await(5, TimeUnit.SECONDS))
                }
                doc.renameTo(newName)
            },
            safChildrenQueryOpenerOverride = { ctx, _, dir, _, _ ->
                if (countLibraryQueriesAfterEndSession.get() &&
                    (dir.name == safRoot.name || dir.name == consoleRootFolderName || dir.name == "SAVEDATA")
                ) {
                    postEndSessionLibraryScanQueries.incrementAndGet()
                }
                dir.listFiles().map { SaveToolsController.SafQueriedEntry.fromDocumentFile(it, ctx) }.iterator() to Closeable {}
            },
        ) { harness ->
            val controller = harness.controller
            val newOwnerIdps = ByteArray(16) { 0x99.toByte() }
            populateVaultWithSyntheticPfdKeys(harness.vault, pfdKeys)
            harness.vault.upsertProfile(
                SavedConsoleProfile(
                    id = "m403-owner",
                    label = "M403 Owner",
                    userId8 = "00000009",
                    accountIdHex16 = "FEDCBA9876543210",
                    psidHex32 = "AA".repeat(16),
                    idpsHex32 = "99".repeat(16),
                ),
                makeActive = true,
            )

            val events = CopyOnWriteArrayList<SaveToolsEvent>()
            val collectJob = launch { controller.events.collect { events += it } }
            try {
                controller.openSaveLibrarySafKeyForTest(safKey)
                awaitCondition { controller.session.value.library.isLoaded && !controller.session.value.library.isScanning }
                val initialGen = controller.session.value.library.committedScanGeneration
                val item = controller.session.value.library.items.single()
                controller.toggleLibrarySelection(item.id, item.sourceRootKey, item.scanGeneration)
                events.clear()

                val sessionGenBefore = controller.currentSessionGenerationForTest()
                controller.batchResignSelectedLibrarySaves(requireConfirmation = false)
                assertTrue("Escrita em lote deveria atingir a promoção em disco", enteredDiskWrite.await(5, TimeUnit.SECONDS))

                // Chama endSession() enquanto a escrita de disco do lote ainda está em voo (antes de refreshSaveLibrarySuspend)!
                controller.endSession()
                assertEquals(sessionGenBefore + 1L, controller.currentSessionGenerationForTest())
                countLibraryQueriesAfterEndSession.set(true)
                events.clear()

                releaseDiskWrite.countDown()
                awaitCondition { !controller.session.value.isBusy }
                delay(80L)

                // A escrita de disco em voo concluiu de forma íntegra e sem transações pendentes:
                val freshSfid = ByteArray(16) { (0x41 + it).toByte() }
                val verifyOwnerKeys = syntheticPfdKeys(mapOf("BLES00701" to freshSfid), consoleId16 = newOwnerIdps)
                try {
                    assertTrue(SavePfdEngine.verifyDirectory(saveDir, verifyOwnerKeys).isFullyVerified)
                } finally {
                    verifyOwnerKeys.clear()
                }
                assertTrue(controller.journal.listPending().isEmpty())

                // Nenhum novo scan pós-lote iniciou e nenhum resultado/snackbar foi publicado após endSession():
                assertEquals(
                    "Nenhuma query de re-scan da biblioteca pode iniciar após endSession()",
                    0,
                    postEndSessionLibraryScanQueries.get(),
                )
                assertFalse(controller.session.value.library.isScanning)
                assertEquals(initialGen, controller.session.value.library.committedScanGeneration)
                assertTrue(
                    "Nenhum snackbar pós-lote pode ser publicado após endSession()",
                    events.isEmpty(),
                )
            } finally {
                collectJob.cancel()
            }
        }
        pfdKeys.clear()
    }

    @Test
    fun wave5cA503PreRestoreFtpBackupAbortsOnUnrecognizedMlsdOrListLineWithoutRestoring() = runBlocking {
        val remoteTargetDir = "/dev_hdd0/home/00000001/savedata/BLES00503-SAVE"
        val origRemoteSfoBytes = buildSyntheticSfoBytes("BLES00503-SAVE", "Remote Original Save")
        val localSaveDir = createSyntheticSaveInDir(
            parent = tmp.newFolder("w5c_a503_local"),
            folderName = "BLES00503-SAVE",
            title = "Local Replacement Save",
            subTitle = "Updated",
            pfdVersion = null,
            copyProtected = false,
            accountIdAscii = null,
            psid16 = null,
            keys = null,
            mtimeMs = 1_704_000_000_000L,
            includeIcon0 = false,
        )

        FakeLoopbackFtpServer(
            existingDirs = mutableSetOf(
                "/dev_hdd0",
                "/dev_hdd0/tmp",
                "/dev_hdd0/home",
                "/dev_hdd0/home/00000001",
                "/dev_hdd0/home/00000001/savedata",
                remoteTargetDir,
            ),
        ).use { server ->
            server.storedFiles["$remoteTargetDir/PARAM.SFO"] = origRemoteSfoBytes

            val idleAndUnlockedDisabledTransport: suspend (ConsoleProfile, String) -> Pair<Int, String> = { _, path ->
                when {
                    path.startsWith("/cpursx") ->
                        200 to "<html><body>CPU: 54°C | RSX: 48°C<br>MEM: 2048 KB (XMB)</body></html>"
                    path.startsWith("/setup") ->
                        200 to """<form><label><input type="checkbox" name="up" value="1"/> Unlock savedata</label></form>"""
                    else -> 404 to "Not Found"
                }
            }

            withHarness(
                ftpPortOverride = server.port,
                httpGetTransportOverride = idleAndUnlockedDisabledTransport,
            ) { harness ->
                val controller = harness.controller
                val console = ConsoleProfile(id = "c-a503", name = "Console", host = "127.0.0.1", port = 8080)
                val events = CopyOnWriteArrayList<SaveToolsEvent>()
                val collectJob = launch { controller.events.collect { events += it } }
                try {
                    controller.openLocalSaveFolder(localSaveDir)
                    awaitCondition { !controller.session.value.isInspecting && controller.session.value.openSave != null }

                    // 1) MLSD 150 com linha irreconhecível durante o backup pré-restore:
                    //    NÃO pode fazer fallback silencioso para LIST nem prosseguir com staging/restore/deleção remota!
                    controller.ftpRestoreOpenSaveToConsole(console)
                    awaitCondition { !controller.session.value.isBusy && controller.session.value.pendingConfirmation != null }

                    server.customMlsdHandler = { dir, dataSock ->
                        if (dir == remoteTargetDir) {
                            dataSock.use { ds ->
                                val out = BufferedWriter(OutputStreamWriter(ds.getOutputStream(), Charsets.UTF_8))
                                out.write("type=file;size=${origRemoteSfoBytes.size};modify=20261220120000; PARAM.SFO\r\n")
                                out.write("corrupted_unrecognized_mlsd_entry_without_facts\r\n")
                                out.flush()
                            }
                            true
                        } else {
                            false
                        }
                    }
                    server.commands.clear()
                    events.clear()

                    controller.confirmPendingOverwrite()
                    awaitCondition { !controller.session.value.isBusy }

                    assertTrue("Backup pré-restore inválido deve emitir erro ao usuário", events.any { it is SaveToolsEvent.ShowSnackbar })
                    assertTrue(
                        "MLSD 150 com linha inválida em modo strict NÃO pode cair silenciosamente para LIST",
                        server.commands.none { it.startsWith("LIST", ignoreCase = true) },
                    )
                    assertTrue(
                        "Nenhum comando FTP de escrita/staging/deleção pode ser enviado após abortar o backup pré-restore (MLSD)",
                        server.commands.none { cmd ->
                            cmd.substringBefore(' ').uppercase(Locale.ROOT) in
                                setOf("MKD", "STOR", "APPE", "RNFR", "RNTO", "DELE", "RMD")
                        },
                    )
                    assertArrayEquals(origRemoteSfoBytes, server.storedFiles["$remoteTargetDir/PARAM.SFO"])
                    assertTrue(controller.journal.listPending().isEmpty())

                    // 2) MLSD 502 (não suportado -> fallback limpo para LIST) + LIST 150 com linha irreconhecível:
                    server.customMlsdHandler = null
                    server.disableMlsdCommand.set(true)
                    server.customListHandler = { dir, dataSock ->
                        if (dir == remoteTargetDir) {
                            dataSock.use { ds ->
                                val out = BufferedWriter(OutputStreamWriter(ds.getOutputStream(), Charsets.UTF_8))
                                out.write("-rw-r--r-- 1 root root ${origRemoteSfoBytes.size} Dec 20 12:00 PARAM.SFO\r\n")
                                out.write("corrupted unrecognized unix list entry\r\n")
                                out.flush()
                            }
                            true
                        } else {
                            false
                        }
                    }

                    controller.ftpRestoreOpenSaveToConsole(console)
                    awaitCondition { !controller.session.value.isBusy && controller.session.value.pendingConfirmation != null }
                    server.commands.clear()
                    events.clear()

                    controller.confirmPendingOverwrite()
                    awaitCondition { !controller.session.value.isBusy }

                    assertTrue(events.any { it is SaveToolsEvent.ShowSnackbar })
                    assertTrue("Quando MLSD retorna 502, o fallback para LIST deve ser tentado", server.commands.any { it.startsWith("LIST", ignoreCase = true) })
                    assertTrue(
                        "Nenhum comando FTP de escrita/staging/deleção pode ser enviado após abortar o backup pré-restore (LIST)",
                        server.commands.none { cmd ->
                            cmd.substringBefore(' ').uppercase(Locale.ROOT) in
                                setOf("MKD", "STOR", "APPE", "RNFR", "RNTO", "DELE", "RMD")
                        },
                    )
                    assertArrayEquals(origRemoteSfoBytes, server.storedFiles["$remoteTargetDir/PARAM.SFO"])
                    assertTrue(controller.journal.listPending().isEmpty())
                } finally {
                    collectJob.cancel()
                }
            }
        }
    }

    @Test
    fun wave5cM501StreamingFtpListingEnforcesBudgetZeroBudgetLineBytesAndIgnoredCapEarly() = runBlocking {
        val remoteDir = "/dev_hdd0/home/00000001/savedata/BLES00501-STREAM"
        val emptyDir = "/dev_hdd0/home/00000001/savedata/BLES00501-EMPTY"
        val ftpClient = ConsoleFtpClient()

        FakeLoopbackFtpServer(
            existingDirs = mutableSetOf(
                "/dev_hdd0",
                "/dev_hdd0/home",
                "/dev_hdd0/home/00000001",
                "/dev_hdd0/home/00000001/savedata",
                remoteDir,
                emptyDir,
            ),
        ).use { server ->
            val cfg = FtpTargetConfig(host = "127.0.0.1", port = server.port)

            // 1) maxEntries negativo deve lançar INVALID_INPUT sem abrir conexão.
            try {
                ftpClient.listDirectory(cfg, remoteDir, strict = true, maxEntries = -1)
                fail("maxEntries < 0 deveria lançar INVALID_INPUT")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.INVALID_INPUT, err.code)
            }

            // 2) maxEntries = 1 enquanto o servidor mantém stream aberto após a 2ª entrada (simulando 10.000 entradas):
            //    deve abortar IMEDIATAMENTE na 2ª entrada sem ler nem acumular as 9.998 restantes!
            val serverHoldAfterTwo = CountDownLatch(1)
            val linesEmittedOnBudget1 = AtomicInteger(0)
            server.customMlsdHandler = { dir, dataSock ->
                if (dir == remoteDir) {
                    dataSock.use { ds ->
                        val out = ds.getOutputStream()
                        for (i in 0 until 10_000) {
                            val line = "type=file;size=4;modify=20261220120000; ITEM_%05d.BIN\r\n".format(Locale.US, i)
                            out.write(line.toByteArray(Charsets.UTF_8))
                            out.flush()
                            val sent = linesEmittedOnBudget1.incrementAndGet()
                            if (sent == 2) {
                                // Segura o stream aberto antes da 3ª linha: só um leitor em streaming real termina aqui!
                                serverHoldAfterTwo.await(3, TimeUnit.SECONDS)
                            }
                        }
                    }
                    true
                } else {
                    false
                }
            }
            try {
                ftpClient.listDirectory(cfg, remoteDir, strict = true, maxEntries = 1)
                fail("2ª entrada com maxEntries = 1 deveria lançar TOO_LARGE em streaming")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.TOO_LARGE, err.code)
                assertEquals("Too many directory entries", err.detail)
            } finally {
                serverHoldAfterTwo.countDown()
            }
            assertTrue(
                "Leitura deve encerrar na 2ª entrada sem consumir as 10.000 linhas: emitidas=${linesEmittedOnBudget1.get()}",
                linesEmittedOnBudget1.get() < 50,
            )

            // 3) maxEntries = 0: diretório vazio (apenas IgnoredSpecial . e ..) passa; 1ª entrada real lança TOO_LARGE imediatamente!
            server.customMlsdHandler = null
            val emptyResult = ftpClient.listDirectory(cfg, emptyDir, strict = true, maxEntries = 0)
            assertTrue(emptyResult.isEmpty())

            val serverHoldAfterFirst = CountDownLatch(1)
            server.customMlsdHandler = { dir, dataSock ->
                if (dir == remoteDir) {
                    dataSock.use { ds ->
                        val out = ds.getOutputStream()
                        out.write("type=cdir;sizd=0; .\r\n".toByteArray(Charsets.UTF_8))
                        out.write("type=file;size=8; FIRST.BIN\r\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                        serverHoldAfterFirst.await(3, TimeUnit.SECONDS)
                    }
                    true
                } else {
                    false
                }
            }
            try {
                ftpClient.listDirectory(cfg, remoteDir, strict = true, maxEntries = 0)
                fail("1ª entrada com maxEntries = 0 deveria lançar TOO_LARGE")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.TOO_LARGE, err.code)
                assertEquals("Too many directory entries", err.detail)
            } finally {
                serverHoldAfterFirst.countDown()
            }

            // 4) Linha excedendo MAX_LISTING_LINE_BYTES (16 KiB) sem \r/\n: fecha data socket no meio da linha com TOO_LARGE!
            val serverHoldOversizedLine = CountDownLatch(1)
            server.customMlsdHandler = { dir, dataSock ->
                if (dir == remoteDir) {
                    dataSock.use { ds ->
                        val out = ds.getOutputStream()
                        val prefix = "type=file;size=1; ".toByteArray(Charsets.UTF_8)
                        out.write(prefix)
                        out.write(ByteArray(16 * 1024 + 64) { 'A'.code.toByte() })
                        out.flush()
                        serverHoldOversizedLine.await(3, TimeUnit.SECONDS)
                    }
                    true
                } else {
                    false
                }
            }
            try {
                ftpClient.listDirectory(cfg, remoteDir, strict = false)
                fail("Linha > 16 KiB deveria lançar TOO_LARGE")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.TOO_LARGE, err.code)
                assertEquals("Directory listing line too long", err.detail)
            } finally {
                serverHoldOversizedLine.countDown()
            }

            // 5) Excesso de linhas IgnoredSpecial (> 64) também aborta com TOO_LARGE!
            val serverHoldIgnored = CountDownLatch(1)
            server.customMlsdHandler = { dir, dataSock ->
                if (dir == remoteDir) {
                    dataSock.use { ds ->
                        val out = ds.getOutputStream()
                        repeat(65) {
                            out.write("type=cdir;sizd=0; .\r\n".toByteArray(Charsets.UTF_8))
                        }
                        out.flush()
                        serverHoldIgnored.await(3, TimeUnit.SECONDS)
                    }
                    true
                } else {
                    false
                }
            }
            try {
                ftpClient.listDirectory(cfg, remoteDir, strict = true)
                fail("> 64 linhas IgnoredSpecial deveria lançar TOO_LARGE")
            } catch (err: ConsoleFtpException) {
                assertEquals(FtpErrorCode.TOO_LARGE, err.code)
            } finally {
                serverHoldIgnored.countDown()
            }

            // 6) Suporte a \r\n, \n, \r e EOF sem quebra final + sessão subsequente saudável após aborts em meio ao stream!
            server.customMlsdHandler = { dir, dataSock ->
                if (dir == remoteDir) {
                    dataSock.use { ds ->
                        val raw = "type=cdir; .\r\n" +
                            "type=file;size=10; CRLF.BIN\r\n" +
                            "type=file;size=20; LF.BIN\n" +
                            "type=file;size=30; CR.BIN\r" +
                            "type=file;size=40; EOF_NO_NL.BIN"
                        ds.getOutputStream().write(raw.toByteArray(Charsets.UTF_8))
                        ds.getOutputStream().flush()
                    }
                    true
                } else {
                    false
                }
            }
            val parsedMixedNewlines = ftpClient.listDirectory(cfg, remoteDir, strict = true, maxEntries = 4)
            assertEquals(
                listOf("CRLF.BIN", "LF.BIN", "CR.BIN", "EOF_NO_NL.BIN"),
                parsedMixedNewlines.map { it.name },
            )

            // 7) B5-01 extra: FakeLoopbackFtpServer resolve RETR com caminho relativo e absoluto contra o cwd ativo.
            server.customMlsdHandler = null
            server.storedFiles["$remoteDir/REL_TEST.BIN"] = byteArrayOf(1, 2, 3, 4)
            server.retrievedResolvedPaths.clear()
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), ftpClient.downloadBytes(cfg, "$remoteDir/REL_TEST.BIN"))
            assertEquals(listOf("$remoteDir/REL_TEST.BIN"), server.retrievedResolvedPaths.toList())
        }
    }

    @Test
    fun wave5cM502SafFileOverwriteAtExact4096EntriesSucceedsAndRollsBackCleanly() = runBlocking {
        val safSaveDir = File(tmp.newFolder("w5c_m502_saf"), "BLES00502-4096").apply { mkdirs() }
        val v1SfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Exact 4096 v1")
        val v2SfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Exact 4096 v2 Updated")
        val v3SfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Exact 4096 v3 Must Rollback")

        File(safSaveDir, "PARAM.SFO").writeBytes(v1SfoBytes)
        for (i in 1..4_095) {
            File(safSaveDir, String.format(Locale.US, "ENTRY_%04d.BIN", i)).writeBytes(byteArrayOf((i and 0x7F).toByte()))
        }
        assertEquals("Pasta SAF deve ter exatamente 4.096 entradas", 4_096, safSaveDir.listFiles()!!.size)

        val failPromoteOnce = AtomicBoolean(false)
        val failSecondChunkWriteOnce = AtomicBoolean(false)
        val disableRenameFallback = AtomicBoolean(false)

        withHarness(
            safDocRenamerOverride = { doc, newName ->
                if (disableRenameFallback.get()) {
                    false
                } else if (failPromoteOnce.get() &&
                    doc.name.orEmpty().startsWith(".cdk_tmp_") &&
                    newName == "PARAM.SFO" &&
                    failPromoteOnce.compareAndSet(true, false)
                ) {
                    false
                } else {
                    doc.renameTo(newName)
                }
            },
            safOutputOpenerOverride = { doc, rawFile ->
                if (failSecondChunkWriteOnce.get() &&
                    doc.name.orEmpty().startsWith(".cdk_tmp_") &&
                    failSecondChunkWriteOnce.compareAndSet(true, false)
                ) {
                    throw IOException("Simulated write failure on 4096-entry folder")
                }
                rawFile.outputStream()
            },
        ) { harness ->
            val controller = harness.controller
            val safDoc = DocumentFile.fromFile(safSaveDir)
            val workLocalDir = tmp.newFolder("w5c_m502_local")
            val localSfo = File(workLocalDir, "PARAM.SFO")

            // 1) Caminho de sucesso com renameTo em pasta com exatas 4.096 entradas:
            localSfo.writeBytes(v2SfoBytes)
            controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
            assertArrayEquals(v2SfoBytes, File(safSaveDir, "PARAM.SFO").readBytes())
            assertEquals(4_096, safSaveDir.listFiles()!!.size)
            assertTrue(safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })

            // 2) Caminho de sucesso via fallback de cópia (sem renameTo) em pasta com exatas 4.096 entradas:
            disableRenameFallback.set(true)
            localSfo.writeBytes(v1SfoBytes)
            controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
            assertArrayEquals(v1SfoBytes, File(safSaveDir, "PARAM.SFO").readBytes())
            assertEquals(4_096, safSaveDir.listFiles()!!.size)
            assertTrue(safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
            disableRenameFallback.set(false)

            // 3) Caminho de falha/rollback na promoção (.cdk_tmp_ -> PARAM.SFO falha após criar .cdk_bak_):
            //    NÃO pode lançar SIZE_LIMIT_EXCEEDED espúrio; deve lançar IO_ERROR, restaurar original e limpar .cdk_tmp_!
            localSfo.writeBytes(v3SfoBytes)
            failPromoteOnce.set(true)
            try {
                controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
                fail("Falha de promoção deveria lançar IO_ERROR")
            } catch (err: SaveKitException) {
                assertEquals("Não deve falhar com SIZE_LIMIT_EXCEEDED espúrio", SaveErrorCode.IO_ERROR, err.code)
            }
            assertArrayEquals("PARAM.SFO original deve ser restaurado no rollback", v1SfoBytes, File(safSaveDir, "PARAM.SFO").readBytes())
            assertEquals("Total de entradas deve voltar a 4.096 após rollback", 4_096, safSaveDir.listFiles()!!.size)
            assertTrue("Nenhum .cdk_tmp_ ou .cdk_bak_ pode restar após rollback", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })

            // 4) Falha na escrita inicial de .cdk_tmp_ em pasta com 4.096 entradas: finally limpa .cdk_tmp_ sem SIZE_LIMIT_EXCEEDED!
            failSecondChunkWriteOnce.set(true)
            try {
                controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
                fail("Falha na escrita inicial deveria lançar IOException")
            } catch (err: IOException) {
                assertEquals("Simulated write failure on 4096-entry folder", err.message)
            }
            assertArrayEquals(v1SfoBytes, File(safSaveDir, "PARAM.SFO").readBytes())
            assertEquals(4_096, safSaveDir.listFiles()!!.size)
            assertTrue(safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })

            // 5) Pasta que já ultrapassa 4.096 entradas regulares (4.097) continua sendo rejeitada com SIZE_LIMIT_EXCEEDED!
            val extra4097 = File(safSaveDir, "EXTRA_4097.BIN").apply { writeBytes(byteArrayOf(0x7F)) }
            assertEquals(4_097, safSaveDir.listFiles()!!.size)
            try {
                controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
                fail("Pasta com 4.097 entradas regulares deveria lançar SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            } finally {
                extra4097.delete()
            }
            assertTrue(safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
        }
    }

    @Test
    fun wave5cM503AndM504EndSessionGuardsRemoteDownloadScannerSnapshotAndRemoteLoading() = runBlocking {
        val remoteSavePath = "/dev_hdd0/home/00000001/savedata/BLES00503-SNAP"
        val remoteEntry = RemoteSaveEntry(
            userId8 = "00000001",
            category = RemoteSaveCategory.CONSOLE,
            folderName = "BLES00503-SNAP",
            remotePath = remoteSavePath,
        )

        FakeLoopbackFtpServer(
            existingDirs = mutableSetOf(
                "/dev_hdd0",
                "/dev_hdd0/home",
                "/dev_hdd0/home/00000001",
                "/dev_hdd0/home/00000001/savedata",
                remoteSavePath,
            ),
        ).use { server ->
            server.storedFiles["/dev_hdd0/home/00000001/localusername"] = "PlayerOne\n".encodeToByteArray()
            server.storedFiles["$remoteSavePath/PARAM.SFO"] = buildSyntheticSfoBytes("BLES00503-SNAP", "Remote Guarded Save")
            server.storedFiles["$remoteSavePath/SAVEDATA.DAT"] = ByteArray(256) { (0x30 + it).toByte() }

            withHarness(ftpPortOverride = server.port) { harness ->
                val controller = harness.controller
                val console = ConsoleProfile(id = "c-m503", name = "Console", host = "127.0.0.1", port = 8080)
                val events = CopyOnWriteArrayList<SaveToolsEvent>()
                val collectJob = launch { controller.events.collect { events += it } }
                try {
                    // --- M5-04a: endSession() durante loadRemoteConsoleUsers reseta isLoadingRemote imediatamente e mantém false ---
                    val mlsdEntered1 = CountDownLatch(1)
                    val mlsdRelease1 = CountDownLatch(1)
                    val interceptMlsd1 = AtomicBoolean(true)
                    server.onBeforeMlsd = {
                        if (interceptMlsd1.compareAndSet(true, false)) {
                            mlsdEntered1.countDown()
                            mlsdRelease1.await(3, TimeUnit.SECONDS)
                        }
                    }

                    controller.loadRemoteConsoleUsers(console)
                    assertTrue(mlsdEntered1.await(3, TimeUnit.SECONDS))
                    assertTrue("isLoadingRemote deve estar true durante loadRemoteConsoleUsers", controller.session.value.isLoadingRemote)

                    controller.endSession()
                    assertFalse("endSession() deve resetar isLoadingRemote imediatamente para false", controller.session.value.isLoadingRemote)
                    events.clear()
                    mlsdRelease1.countDown()
                    delay(80L)
                    assertFalse("isLoadingRemote deve permanecer false após término da tarefa cancelada", controller.session.value.isLoadingRemote)
                    assertTrue(events.isEmpty())

                    // --- M5-04b: endSession() durante selectRemoteUserAndLoadSaves reseta isLoadingRemote imediatamente e mantém false ---
                    val mlsdEntered2 = CountDownLatch(1)
                    val mlsdRelease2 = CountDownLatch(1)
                    val interceptMlsd2 = AtomicBoolean(true)
                    server.onBeforeMlsd = {
                        if (interceptMlsd2.compareAndSet(true, false)) {
                            mlsdEntered2.countDown()
                            mlsdRelease2.await(3, TimeUnit.SECONDS)
                        }
                    }

                    controller.selectRemoteUserAndLoadSaves(console, "00000001")
                    assertTrue(mlsdEntered2.await(3, TimeUnit.SECONDS))
                    assertTrue("isLoadingRemote deve estar true durante selectRemoteUserAndLoadSaves", controller.session.value.isLoadingRemote)

                    controller.endSession()
                    assertFalse("endSession() deve resetar isLoadingRemote imediatamente em selectRemoteUserAndLoadSaves", controller.session.value.isLoadingRemote)
                    events.clear()
                    mlsdRelease2.countDown()
                    delay(80L)
                    assertFalse(controller.session.value.isLoadingRemote)
                    assertTrue(events.isEmpty())
                    server.onBeforeMlsd = null

                    // --- M5-03a: downloadAndOpenRemoteSave quando endSession() roda durante o download ---
                    val retrEnteredOpen = CountDownLatch(1)
                    val retrReleaseOpen = CountDownLatch(1)
                    val interceptRetrOpen = AtomicBoolean(true)
                    server.onBeforeRetrTransfer = { path ->
                        if (path.endsWith("/SAVEDATA.DAT") && interceptRetrOpen.compareAndSet(true, false)) {
                            retrEnteredOpen.countDown()
                            retrReleaseOpen.await(3, TimeUnit.SECONDS)
                        }
                    }

                    controller.downloadAndOpenRemoteSave(console, remoteEntry)
                    assertTrue(retrEnteredOpen.await(3, TimeUnit.SECONDS))
                    controller.endSession()
                    events.clear()
                    retrReleaseOpen.countDown()
                    awaitCondition { !controller.session.value.isBusy && !controller.session.value.isInspecting }
                    delay(60L)

                    assertNull("downloadAndOpenRemoteSave não pode abrir save após endSession()", controller.session.value.openSave)
                    assertNull(
                        "downloadAndOpenRemoteSave não pode mutar remoteCaptureTargetEntry após endSession()",
                        controller.session.value.scannerState.remoteCaptureTargetEntry,
                    )
                    assertTrue("Nenhum snackbar pode ser emitido após endSession() em downloadAndOpenRemoteSave", events.isEmpty())

                    // --- M5-03b: captureRemoteSnapshotForScanner quando endSession() roda durante o download ---
                    // Carrega a lista de saves remotos primeiro na nova sessão para ter alvo válido:
                    server.onBeforeRetrTransfer = null
                    controller.selectRemoteUserAndLoadSaves(console, "00000001")
                    awaitCondition { !controller.session.value.isLoadingRemote && controller.session.value.remoteSaves.isNotEmpty() }
                    events.clear()

                    val retrEnteredSnap = CountDownLatch(1)
                    val retrReleaseSnap = CountDownLatch(1)
                    val interceptRetrSnap = AtomicBoolean(true)
                    server.onBeforeRetrTransfer = { path ->
                        if (path.endsWith("/SAVEDATA.DAT") && interceptRetrSnap.compareAndSet(true, false)) {
                            retrEnteredSnap.countDown()
                            retrReleaseSnap.await(3, TimeUnit.SECONDS)
                        }
                    }

                    controller.captureRemoteSnapshotForScanner(console, isSnapshotB = false)
                    assertTrue(retrEnteredSnap.await(3, TimeUnit.SECONDS))
                    controller.endSession()
                    events.clear()
                    retrReleaseSnap.countDown()
                    awaitCondition { !controller.session.value.isBusy }
                    delay(60L)

                    assertEquals(
                        "captureRemoteSnapshotForScanner não pode reabrir VALUE_SCANNER após endSession()",
                        SaveSubScreen.NONE,
                        controller.session.value.activeSubScreen,
                    )
                    assertNull(
                        "captureRemoteSnapshotForScanner não pode gravar fileA na sessão encerrada",
                        controller.session.value.scannerState.fileA,
                    )
                    assertTrue("Nenhum snackbar pode ser emitido após endSession() em captureRemoteSnapshotForScanner", events.isEmpty())

                    val snapCacheA = File(harness.cacheDir, "savetools/ftp_snap_A")
                    val snapCacheDec = File(harness.cacheDir, "savetools/ftp_snap_dec")
                    assertTrue(
                        "Diretório de staging ftp_snap_A deve ser integralmente removido após endSession()",
                        !snapCacheA.exists() || snapCacheA.listFiles().orEmpty().isEmpty(),
                    )
                    assertTrue(
                        "Diretório de staging ftp_snap_dec deve estar vazio após endSession()",
                        !snapCacheDec.exists() || snapCacheDec.listFiles().orEmpty().isEmpty(),
                    )
                } finally {
                    collectJob.cancel()
                }
            }
        }
    }

    @Test
    fun wave6bM601SafPrePromotionCapacityGuardRejectsNew4097thEntryAndRaceWindow() = runBlocking {
        val safSaveDir = File(tmp.newFolder("w6b_m601_saf"), "BLES00601-4096").apply { mkdirs() }
        val v1SfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Exact 4096 PreGuard")
        File(safSaveDir, "PARAM.SFO").writeBytes(v1SfoBytes)
        for (i in 1..4_095) {
            File(safSaveDir, String.format(Locale.US, "ENTRY_%04d.BIN", i)).writeBytes(byteArrayOf((i and 0x7F).toByte()))
        }
        assertEquals("Pasta SAF inicial deve ter exatas 4.096 entradas regulares", 4_096, safSaveDir.listFiles()!!.size)

        val disableRenameFallback = AtomicBoolean(false)
        val fileCreateCalls = AtomicInteger(0)
        val injectConcurrent4096thOnTmpWrite = AtomicBoolean(false)

        withHarness(
            safFileCreatorOverride = { dir, exactName, parentDir ->
                fileCreateCalls.incrementAndGet()
                val target = SavePathSafety.resolve(parentDir, exactName)
                runCatching {
                    Files.newOutputStream(
                        target.toPath(),
                        java.nio.file.StandardOpenOption.CREATE_NEW,
                        java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS,
                    ).close()
                    dir.findFile(exactName)
                }.getOrNull()
            },
            safDocRenamerOverride = { doc, newName ->
                if (disableRenameFallback.get()) {
                    false
                } else {
                    doc.renameTo(newName)
                }
            },
            safOutputOpenerOverride = { doc, rawFile ->
                if (injectConcurrent4096thOnTmpWrite.get() &&
                    doc.name.orEmpty().startsWith(".cdk_tmp_") &&
                    injectConcurrent4096thOnTmpWrite.compareAndSet(true, false)
                ) {
                    File(safSaveDir, "CONCURRENT_4096.BIN").writeBytes(byteArrayOf(0x5A))
                }
                rawFile.outputStream()
            },
        ) { harness ->
            val controller = harness.controller
            val safDoc = DocumentFile.fromFile(safSaveDir)
            val workLocalDir = tmp.newFolder("w6b_m601_local")
            val localNewFile = File(workLocalDir, "NEW_4097.BIN").apply {
                writeBytes(byteArrayOf(0x42, 0x43, 0x44))
            }

            // 1) Pasta já em 4.096 entradas + arquivo inédito (provedor com renameTo):
            //    deve falhar imediatamente com SIZE_LIMIT_EXCEEDED sem criar .cdk_tmp_ nem tocar na pasta!
            disableRenameFallback.set(false)
            fileCreateCalls.set(0)
            try {
                controller.writeLocalFileToSafDir(localNewFile, safDoc, "NEW_4097.BIN")
                fail("Escrita de arquivo inédito em pasta com 4.096 entradas deveria lançar SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }
            assertEquals("Não pode criar .cdk_tmp_ quando a pasta já está no limite de 4.096", 0, fileCreateCalls.get())
            assertEquals("Pasta deve manter exatas 4.096 entradas", 4_096, safSaveDir.listFiles()!!.size)
            assertFalse("NEW_4097.BIN jamais pode existir", File(safSaveDir, "NEW_4097.BIN").exists())
            assertTrue("Nenhum arquivo de staging .cdk_ pode restar", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })

            // 2) Pasta já em 4.096 entradas + arquivo inédito (provedor sem renameTo / fallback por cópia):
            //    deve falhar imediatamente com SIZE_LIMIT_EXCEEDED sem criar .cdk_tmp_ nem NEW_4097.BIN!
            disableRenameFallback.set(true)
            fileCreateCalls.set(0)
            try {
                controller.writeLocalFileToSafDir(localNewFile, safDoc, "NEW_4097.BIN")
                fail("Escrita de arquivo inédito sem renameTo em pasta com 4.096 entradas deveria lançar SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }
            assertEquals("Não pode criar arquivo algum quando já há 4.096 entradas", 0, fileCreateCalls.get())
            assertEquals("Pasta deve manter exatas 4.096 entradas", 4_096, safSaveDir.listFiles()!!.size)
            assertFalse("NEW_4097.BIN jamais pode existir", File(safSaveDir, "NEW_4097.BIN").exists())
            assertTrue("Nenhum arquivo de staging .cdk_ pode restar", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })

            // 3) Janela de corrida (4.095 -> 4.096 entradas regulares durante a escrita de .cdk_tmp_):
            //    deve barrar ANTES da promoção (tanto com renameTo quanto sem renameTo) e limpar .cdk_tmp_ no finally!
            assertTrue(File(safSaveDir, "ENTRY_4095.BIN").delete())
            assertEquals(4_095, safSaveDir.listFiles()!!.size)

            for (withoutRename in listOf(false, true)) {
                disableRenameFallback.set(withoutRename)
                fileCreateCalls.set(0)
                injectConcurrent4096thOnTmpWrite.set(true)
                try {
                    controller.writeLocalFileToSafDir(localNewFile, safDoc, "NEW_4097.BIN")
                    fail("Corrida 4.095 -> 4.096 deveria abortar com SIZE_LIMIT_EXCEEDED antes da promoção (withoutRename=$withoutRename)")
                } catch (err: SaveKitException) {
                    assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
                }
                assertEquals("Apenas o .cdk_tmp_ inicial poderia ter sido criado antes do bloqueio pós-escrita", 1, fileCreateCalls.get())
                assertTrue("CONCURRENT_4096.BIN inserido na corrida deve permanecer", File(safSaveDir, "CONCURRENT_4096.BIN").exists())
                assertFalse("NEW_4097.BIN jamais pode ser promovido/criado", File(safSaveDir, "NEW_4097.BIN").exists())
                assertTrue("Bloco finally deve limpar .cdk_tmp_ integralmente", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
                assertEquals("Pasta deve permanecer com exatas 4.096 entradas regulares", 4_096, safSaveDir.listFiles()!!.size)

                // Restaura para 4.095 antes da próxima iteração do loop.
                assertTrue(File(safSaveDir, "CONCURRENT_4096.BIN").delete())
            }
        }
    }

    @Test
    fun wave6bM602VerifiedAuxiliaryDeleteRejectsResidualBakAndTmpOnSafWrite() = runBlocking {
        val safSaveDir = File(tmp.newFolder("w6b_m602_saf"), "BLES00602-AUX").apply { mkdirs() }
        val v1SfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Verified Aux v1")
        val v2SfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Verified Aux v2")
        val extraBytes = byteArrayOf(0x10, 0x20, 0x30, 0x40)

        File(safSaveDir, "PARAM.SFO").writeBytes(v1SfoBytes)

        val disableRenameFallback = AtomicBoolean(false)
        val failBakDeleteFalse = AtomicBoolean(false)
        val failBakDeleteSilentNoop = AtomicBoolean(false)
        val failTmpDeleteFalse = AtomicBoolean(false)
        val failTmpDeleteSilentNoop = AtomicBoolean(false)

        withHarness(
            safDocRenamerOverride = { doc, newName ->
                if (disableRenameFallback.get()) {
                    false
                } else {
                    doc.renameTo(newName)
                }
            },
            safDocDeleterOverride = { doc ->
                val name = doc.name.orEmpty()
                when {
                    name.startsWith(".cdk_bak_") && failBakDeleteFalse.get() -> false
                    name.startsWith(".cdk_bak_") && failBakDeleteSilentNoop.get() -> true
                    name.startsWith(".cdk_tmp_") && failTmpDeleteFalse.get() -> false
                    name.startsWith(".cdk_tmp_") && failTmpDeleteSilentNoop.get() -> true
                    else -> doc.delete()
                }
            },
        ) { harness ->
            val controller = harness.controller
            val safDoc = DocumentFile.fromFile(safSaveDir)
            val workLocalDir = tmp.newFolder("w6b_m602_local")
            val localSfo = File(workLocalDir, "PARAM.SFO").apply { writeBytes(v2SfoBytes) }
            val localExtra = File(workLocalDir, "EXTRA.DAT").apply { writeBytes(extraBytes) }

            // (a1) Caminho renameTo: provedor retorna false ao apagar .cdk_bak_ -> DEVE lançar IO_ERROR!
            disableRenameFallback.set(false)
            failBakDeleteFalse.set(true)
            try {
                controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
                fail("Falha ao remover .cdk_bak_ (retorno false) jamais pode reportar sucesso")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            } finally {
                failBakDeleteFalse.set(false)
                safSaveDir.listFiles().orEmpty().filter { it.name.startsWith(".cdk_") }.forEach { it.delete() }
                File(safSaveDir, "PARAM.SFO").writeBytes(v1SfoBytes)
            }

            // (a2) Caminho renameTo: provedor retorna true mas mantém .cdk_bak_ presente -> DEVE lançar IO_ERROR!
            failBakDeleteSilentNoop.set(true)
            try {
                controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
                fail("Permanência residual de .cdk_bak_ jamais pode reportar sucesso")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            } finally {
                failBakDeleteSilentNoop.set(false)
                safSaveDir.listFiles().orEmpty().filter { it.name.startsWith(".cdk_") }.forEach { it.delete() }
                File(safSaveDir, "PARAM.SFO").writeBytes(v1SfoBytes)
            }

            // (b1) Caminho fallback por cópia (sem renameTo) em novo arquivo: retorno false ao apagar .cdk_tmp_ -> DEVE lançar IO_ERROR!
            disableRenameFallback.set(true)
            failTmpDeleteFalse.set(true)
            try {
                controller.writeLocalFileToSafDir(localExtra, safDoc, "EXTRA.DAT")
                fail("Falha ao remover .cdk_tmp_ no fallback por cópia (novo arquivo) jamais pode reportar sucesso")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            } finally {
                failTmpDeleteFalse.set(false)
                safSaveDir.listFiles().orEmpty().filter { it.name.startsWith(".cdk_") || it.name == "EXTRA.DAT" }.forEach { it.delete() }
            }

            // (b2) Caminho fallback por cópia (sem renameTo) em sobrescrita: retorno false ao apagar .cdk_tmp_ -> DEVE lançar IO_ERROR!
            failTmpDeleteFalse.set(true)
            try {
                controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
                fail("Falha ao remover .cdk_tmp_ no fallback por cópia (sobrescrita) jamais pode reportar sucesso")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            } finally {
                failTmpDeleteFalse.set(false)
            }
            assertArrayEquals("Original deve ser restaurado via backup local quando promoção/limpeza falha", v1SfoBytes, File(safSaveDir, "PARAM.SFO").readBytes())
            safSaveDir.listFiles().orEmpty().filter { it.name.startsWith(".cdk_") }.forEach { it.delete() }

            // (b3) Caminho fallback por cópia (sem renameTo): retorno true silencioso mantendo .cdk_tmp_ -> DEVE lançar IO_ERROR!
            failTmpDeleteSilentNoop.set(true)
            try {
                controller.writeLocalFileToSafDir(localExtra, safDoc, "EXTRA.DAT")
                fail("Permanência residual de .cdk_tmp_ jamais pode reportar sucesso")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            } finally {
                failTmpDeleteSilentNoop.set(false)
                safSaveDir.listFiles().orEmpty().filter { it.name.startsWith(".cdk_") || it.name == "EXTRA.DAT" }.forEach { it.delete() }
            }

            // Controle positivo: com deleção normal, ambos os caminhos concluem sem resíduos auxiliares.
            disableRenameFallback.set(false)
            controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
            assertArrayEquals(v2SfoBytes, File(safSaveDir, "PARAM.SFO").readBytes())
            disableRenameFallback.set(true)
            controller.writeLocalFileToSafDir(localExtra, safDoc, "EXTRA.DAT")
            assertArrayEquals(extraBytes, File(safSaveDir, "EXTRA.DAT").readBytes())
            assertTrue(safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
        }
    }

    @Test
    fun wave7bM601SafRenameRaceCapacityGuardAndOverflowTempCleanup() = runBlocking {
        val safSaveDir = File(tmp.newFolder("w7b_m601_saf"), "BLES00701-RACE").apply { mkdirs() }
        val sfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Wave 7B Rename Race")
        File(safSaveDir, "PARAM.SFO").writeBytes(sfoBytes)
        for (i in 1..4_094) {
            File(safSaveDir, String.format(Locale.US, "ENTRY_%04d.BIN", i)).writeBytes(byteArrayOf((i and 0x7F).toByte()))
        }
        assertEquals("Pasta SAF inicial deve ter exatas 4.095 entradas regulares", 4_095, safSaveDir.listFiles()!!.size)

        val fileCreateCalls = AtomicInteger(0)
        val renameRaceMode = AtomicInteger(0)
        val sawRenamedBeforeRollback = AtomicBoolean(false)

        withHarness(
            safFileCreatorOverride = { dir, exactName, parentDir ->
                fileCreateCalls.incrementAndGet()
                val target = SavePathSafety.resolve(parentDir, exactName)
                runCatching {
                    Files.newOutputStream(
                        target.toPath(),
                        java.nio.file.StandardOpenOption.CREATE_NEW,
                        java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS,
                    ).close()
                    dir.findFile(exactName)
                }.getOrNull()
            },
            safDocRenamerOverride = { doc, newName ->
                if (!doc.name.orEmpty().startsWith(".cdk_tmp_")) {
                    doc.renameTo(newName)
                } else {
                    when (renameRaceMode.getAndSet(0)) {
                        1 -> {
                            File(safSaveDir, "EXT_4096.BIN").writeBytes(byteArrayOf(0x61))
                            false
                        }
                        2 -> {
                            File(safSaveDir, "EXT_4096.BIN").writeBytes(byteArrayOf(0x61))
                            File(safSaveDir, "EXT_4097.BIN").writeBytes(byteArrayOf(0x62))
                            false
                        }
                        3 -> {
                            File(safSaveDir, "EXT_4096.BIN").writeBytes(byteArrayOf(0x61))
                            File(safSaveDir, "EXT_4097.BIN").writeBytes(byteArrayOf(0x62))
                            val renamed = doc.renameTo(newName)
                            sawRenamedBeforeRollback.set(renamed && File(safSaveDir, newName).exists())
                            renamed
                        }
                        else -> doc.renameTo(newName)
                    }
                }
            },
        ) { harness ->
            val controller = harness.controller
            val safDoc = DocumentFile.fromFile(safSaveDir)
            val workLocalDir = tmp.newFolder("w7b_m601_local")
            val localNewFile = File(workLocalDir, "NEW_4097.BIN").apply {
                writeBytes(byteArrayOf(0x51, 0x52, 0x53))
            }

            // 1) Corrida durante safDocRenamer (4.095 -> 4.096 + retorno false -> fallback por cópia):
            //    deve abortar com SIZE_LIMIT_EXCEEDED ANTES de criar finalDoc, sem 4.097º arquivo e sem .cdk_tmp_!
            fileCreateCalls.set(0)
            renameRaceMode.set(1)
            try {
                controller.writeLocalFileToSafDir(localNewFile, safDoc, "NEW_4097.BIN")
                fail("Fallback por cópia após corrida para 4.096 entradas deveria lançar SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }
            assertEquals("Somente .cdk_tmp_ poderia ter sido criado (nunca finalDoc)", 1, fileCreateCalls.get())
            assertFalse("NEW_4097.BIN jamais pode ser criado", File(safSaveDir, "NEW_4097.BIN").exists())
            assertTrue("EXT_4096.BIN externo deve permanecer", File(safSaveDir, "EXT_4096.BIN").exists())
            assertTrue("Zero resíduo .cdk_ após aborto no fallback", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
            assertEquals("Exatas 4.096 entradas devem permanecer", 4_096, safSaveDir.listFiles()!!.size)
            assertTrue(File(safSaveDir, "EXT_4096.BIN").delete())
            assertEquals(4_095, safSaveDir.listFiles()!!.size)

            // 2) Corrida durante safDocRenamer inserindo 2 entradas externas (4.097 regulares) + retorno false:
            //    mesmo com a pasta acima de 4.096, finally deve limpar .cdk_tmp_ diretamente pelo handle tmpDoc!
            fileCreateCalls.set(0)
            renameRaceMode.set(2)
            try {
                controller.writeLocalFileToSafDir(localNewFile, safDoc, "NEW_4097.BIN")
                fail("Overflow concorrente para 4.097 entradas deveria lançar SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }
            assertEquals("Somente .cdk_tmp_ poderia ter sido criado", 1, fileCreateCalls.get())
            assertFalse("NEW_4097.BIN jamais pode ser criado", File(safSaveDir, "NEW_4097.BIN").exists())
            assertTrue("EXT_4096.BIN externo deve permanecer", File(safSaveDir, "EXT_4096.BIN").exists())
            assertTrue("EXT_4097.BIN externo deve permanecer", File(safSaveDir, "EXT_4097.BIN").exists())
            assertTrue("Zero resíduo .cdk_ mesmo com pasta acima de 4.096", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
            assertEquals("Apenas as 4.095 + 2 entradas externas devem permanecer", 4_097, safSaveDir.listFiles()!!.size)
            assertTrue(File(safSaveDir, "EXT_4096.BIN").delete())
            assertTrue(File(safSaveDir, "EXT_4097.BIN").delete())
            assertEquals(4_095, safSaveDir.listFiles()!!.size)

            // 3) Corrida durante safDocRenamer inserindo 2 entradas externas + rename retornando true:
            //    verificação pós-rename detecta overflow, remove NEW_4097.BIN recém-promovido e relança SIZE_LIMIT_EXCEEDED!
            fileCreateCalls.set(0)
            sawRenamedBeforeRollback.set(false)
            renameRaceMode.set(3)
            try {
                controller.writeLocalFileToSafDir(localNewFile, safDoc, "NEW_4097.BIN")
                fail("Overflow concorrente durante rename bem-sucedido deveria lançar SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }
            assertTrue("NEW_4097.BIN chegou a ser renomeado antes da reversão pós-rename", sawRenamedBeforeRollback.get())
            assertFalse("NEW_4097.BIN recém-promovido deve ser removido na reversão", File(safSaveDir, "NEW_4097.BIN").exists())
            assertTrue("EXT_4096.BIN externo deve permanecer", File(safSaveDir, "EXT_4096.BIN").exists())
            assertTrue("EXT_4097.BIN externo deve permanecer", File(safSaveDir, "EXT_4097.BIN").exists())
            assertTrue("Zero resíduo .cdk_ após limpeza pós-rename", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
            assertEquals("Apenas as 4.095 + 2 entradas externas devem permanecer", 4_097, safSaveDir.listFiles()!!.size)
        }
    }

    @Test
    fun wave7bM602SafCreateExactNameGuardAndAuxDocFallback() = runBlocking {
        val safSaveDir = File(tmp.newFolder("w7b_m602_saf"), "BLES00702-EXACT").apply { mkdirs() }
        val sfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Wave 7B Exact Temp")
        val extraBytes = byteArrayOf(0x21, 0x22, 0x23, 0x24)
        File(safSaveDir, "PARAM.SFO").writeBytes(sfoBytes)

        val rewriteTempSuffix = AtomicBoolean(true)
        val observedRewrittenName = AtomicReference<String?>(null)
        val disableRenameFallback = AtomicBoolean(false)
        val hideTmpFromChildrenQuery = AtomicBoolean(false)
        val failHiddenTmpDocDelete = AtomicBoolean(false)

        withHarness(
            safFileCreatorOverride = { dir, exactName, parentDir ->
                val actualName = if (rewriteTempSuffix.get() && exactName.startsWith(".cdk_tmp_")) {
                    "${exactName}.bin".also { observedRewrittenName.set(it) }
                } else {
                    exactName
                }
                val target = SavePathSafety.resolve(parentDir, actualName)
                runCatching {
                    Files.newOutputStream(
                        target.toPath(),
                        java.nio.file.StandardOpenOption.CREATE_NEW,
                        java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS,
                    ).close()
                    dir.findFile(actualName)
                }.getOrNull()
            },
            safDocRenamerOverride = { doc, newName ->
                if (disableRenameFallback.get()) {
                    false
                } else {
                    doc.renameTo(newName)
                }
            },
            safChildrenQueryOpenerOverride = { ctx, _, dir, _, _ ->
                val entries = dir.listFiles()
                    .filterNot { hideTmpFromChildrenQuery.get() && it.name.orEmpty().startsWith(".cdk_tmp_") }
                    .map { SaveToolsController.SafQueriedEntry.fromDocumentFile(it, ctx) }
                entries.iterator() to Closeable {}
            },
            safDocDeleterOverride = { doc ->
                if (failHiddenTmpDocDelete.get() && doc.name.orEmpty().startsWith(".cdk_tmp_")) {
                    false
                } else {
                    doc.delete()
                }
            },
        ) { harness ->
            val controller = harness.controller
            val safDoc = DocumentFile.fromFile(safSaveDir)
            val workLocalDir = tmp.newFolder("w7b_m602_local")
            val localExtra = File(workLocalDir, "EXTRA.DAT").apply { writeBytes(extraBytes) }

            // 1) Provedor SAF reescreve .cdk_tmp_xxxx para .cdk_tmp_xxxx.bin -> IO_ERROR imediato + limpeza do arquivo reescrito!
            try {
                controller.writeLocalFileToSafDir(localExtra, safDoc, "EXTRA.DAT")
                fail("Reescrita de nome pelo provedor SAF deveria lançar IO_ERROR")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            }
            val rewrittenName = observedRewrittenName.get()
            assertNotNull("Provedor simulado deve ter criado o sufixo .bin", rewrittenName)
            assertTrue(rewrittenName!!.endsWith(".bin"))
            assertFalse("Arquivo .cdk_tmp_xxxx.bin deve ser removido imediatamente", File(safSaveDir, rewrittenName).exists())
            assertFalse("EXTRA.DAT jamais pode ser criado após rejeição do staging", File(safSaveDir, "EXTRA.DAT").exists())
            assertTrue("Zero resíduo na pasta SAF", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
            assertEquals(listOf("PARAM.SFO"), safSaveDir.listFiles()!!.map { it.name })

            // 2) Fallback auxDoc em deleteSafAuxiliaryStrictOrThrow quando .cdk_tmp_ fica oculto na listagem:
            rewriteTempSuffix.set(false)
            disableRenameFallback.set(true)
            hideTmpFromChildrenQuery.set(true)

            // 2a) Falha na deleção via auxDoc -> propaga IO_ERROR!
            failHiddenTmpDocDelete.set(true)
            try {
                controller.writeLocalFileToSafDir(localExtra, safDoc, "EXTRA.DAT")
                fail("Falha ao remover auxDoc oculto deveria lançar IO_ERROR")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            } finally {
                failHiddenTmpDocDelete.set(false)
                safSaveDir.listFiles().orEmpty().filter { it.name.startsWith(".cdk_") || it.name == "EXTRA.DAT" }.forEach { it.delete() }
            }

            // 2b) Deleção via auxDoc bem-sucedida -> conclui sem deixar .cdk_tmp_ residual!
            controller.writeLocalFileToSafDir(localExtra, safDoc, "EXTRA.DAT")
            assertArrayEquals(extraBytes, File(safSaveDir, "EXTRA.DAT").readBytes())
            assertTrue("auxDoc oculto deve ser removido diretamente sem resíduo", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
        }
    }

    @Test
    fun wave8aM601SafCopyFallbackFinalDocRaceCleanupAndPostPromoteOverflow() = runBlocking {
        val safSaveDir = File(tmp.newFolder("w8a_m601_saf"), "BLES00801-RACE").apply { mkdirs() }
        val sfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Wave 8A Copy Race")
        File(safSaveDir, "PARAM.SFO").writeBytes(sfoBytes)
        for (i in 1..4_094) {
            File(safSaveDir, String.format(Locale.US, "ENTRY_%04d.BIN", i)).writeBytes(byteArrayOf((i and 0x7F).toByte()))
        }
        assertEquals("Pasta SAF inicial deve ter exatas 4.095 entradas regulares", 4_095, safSaveDir.listFiles()!!.size)

        val fileCreateCalls = AtomicInteger(0)
        val injectOnFinalDocCreate = AtomicBoolean(false)
        val sawFinalDocCreated = AtomicBoolean(false)
        val injectAfterTmpDeletedOnFinalVerify = AtomicBoolean(false)
        val sawTmpDeleted = AtomicBoolean(false)
        val postTmpDeleteQueries = AtomicInteger(0)

        withHarness(
            safDocRenamerOverride = { _, _ -> false },
            safFileCreatorOverride = { dir, exactName, parentDir ->
                fileCreateCalls.incrementAndGet()
                if (exactName == "NEW_4097.BIN" && injectOnFinalDocCreate.compareAndSet(true, false)) {
                    File(safSaveDir, "EXT_4096.BIN").writeBytes(byteArrayOf(0x61))
                }
                val target = SavePathSafety.resolve(parentDir, exactName)
                val created = runCatching {
                    Files.newOutputStream(
                        target.toPath(),
                        java.nio.file.StandardOpenOption.CREATE_NEW,
                        java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS,
                    ).close()
                    dir.findFile(exactName)
                }.getOrNull()
                if (exactName == "NEW_4097.BIN" && created != null) {
                    sawFinalDocCreated.set(File(safSaveDir, exactName).exists())
                }
                created
            },
            safDocDeleterOverride = { doc ->
                val name = doc.name.orEmpty()
                val ok = doc.delete()
                if (ok && name.startsWith(".cdk_tmp_") && injectAfterTmpDeletedOnFinalVerify.get()) {
                    sawTmpDeleted.set(true)
                    postTmpDeleteQueries.set(0)
                }
                ok
            },
            safChildrenQueryOpenerOverride = { ctx, _, dir, _, _ ->
                if (injectAfterTmpDeletedOnFinalVerify.get() &&
                    sawTmpDeleted.get() &&
                    postTmpDeleteQueries.incrementAndGet() == 2
                ) {
                    injectAfterTmpDeletedOnFinalVerify.set(false)
                    File(safSaveDir, "EXT_4096.BIN").writeBytes(byteArrayOf(0x62))
                }
                dir.listFiles().map { SaveToolsController.SafQueriedEntry.fromDocumentFile(it, ctx) }.iterator() to Closeable {}
            },
        ) { harness ->
            val controller = harness.controller
            val safDoc = DocumentFile.fromFile(safSaveDir)
            val workLocalDir = tmp.newFolder("w8a_m601_local")
            val localNewFile = File(workLocalDir, "NEW_4097.BIN").apply {
                writeBytes(byteArrayOf(0x71, 0x72, 0x73))
            }

            // 1) Corrida entre a revalidação pré-fallback e a criação de finalDoc (4.095 -> 4.096 externa + NEW_4097.BIN):
            //    deve abortar com SIZE_LIMIT_EXCEEDED, remover AMBOS NEW_4097.BIN e .cdk_tmp_, e deixar exatas 4.096 entradas!
            fileCreateCalls.set(0)
            sawFinalDocCreated.set(false)
            injectOnFinalDocCreate.set(true)
            try {
                controller.writeLocalFileToSafDir(localNewFile, safDoc, "NEW_4097.BIN")
                fail("Corrida na criação de finalDoc no fallback por cópia deveria lançar SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }
            assertTrue("finalDoc (NEW_4097.BIN) deve ter sido criado antes da checagem pós-criação", sawFinalDocCreated.get())
            assertEquals("Tanto .cdk_tmp_ quanto NEW_4097.BIN foram criados antes da reversão", 2, fileCreateCalls.get())
            assertFalse("NEW_4097.BIN deve ser removido no catch de promoteSafTempOrCopyFallback", File(safSaveDir, "NEW_4097.BIN").exists())
            assertTrue("EXT_4096.BIN externo deve permanecer intacto", File(safSaveDir, "EXT_4096.BIN").exists())
            assertTrue("Zero resíduo .cdk_ após limpeza de finalDoc e .cdk_tmp_", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
            assertEquals("Exatas 4.096 entradas regulares devem permanecer", 4_096, safSaveDir.listFiles()!!.size)

            // 2) Corrida após a promoção concluir (durante a verificação pós-promoção em writeLocalFileToSafDir):
            //    deve remover o arquivo final recém-promovido ao capturar SIZE_LIMIT_EXCEEDED e deixar exatas 4.096 entradas!
            assertTrue(File(safSaveDir, "EXT_4096.BIN").delete())
            assertEquals(4_095, safSaveDir.listFiles()!!.size)
            fileCreateCalls.set(0)
            sawFinalDocCreated.set(false)
            sawTmpDeleted.set(false)
            injectAfterTmpDeletedOnFinalVerify.set(true)
            try {
                controller.writeLocalFileToSafDir(localNewFile, safDoc, "NEW_4097.BIN")
                fail("Corrida pós-promoção na verificação final deveria lançar SIZE_LIMIT_EXCEEDED")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.SIZE_LIMIT_EXCEEDED, err.code)
            }
            assertTrue("finalDoc chegou a ser criado e .cdk_tmp_ removido antes da verificação final", sawFinalDocCreated.get() && sawTmpDeleted.get())
            assertFalse("NEW_4097.BIN recém-promovido deve ser limpo em writeLocalFileToSafDir", File(safSaveDir, "NEW_4097.BIN").exists())
            assertTrue("EXT_4096.BIN externo deve permanecer intacto", File(safSaveDir, "EXT_4096.BIN").exists())
            assertTrue("Zero resíduo .cdk_ na pasta SAF", safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
            assertEquals("Exatas 4.096 entradas regulares devem permanecer", 4_096, safSaveDir.listFiles()!!.size)
        }
    }

    @Test
    fun wave8aM602FakeTrueDeleteHiddenFromCursorStillRejectedViaExistsForBakAndTmp() = runBlocking {
        val safSaveDir = File(tmp.newFolder("w8a_m602_saf"), "BLES00802-AUX").apply { mkdirs() }
        val v1SfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Wave 8A Aux Exists v1")
        val v2SfoBytes = buildSyntheticSfoBytesWithoutSavedataDir("Wave 8A Aux Exists v2")
        val extraBytes = byteArrayOf(0x31, 0x32, 0x33, 0x34)
        File(safSaveDir, "PARAM.SFO").writeBytes(v1SfoBytes)

        val disableRenameFallback = AtomicBoolean(false)
        val fakeDeleteAndHideBak = AtomicBoolean(false)
        val fakeDeleteAndHideTmp = AtomicBoolean(false)
        val hiddenAuxNames = ConcurrentHashMap.newKeySet<String>()
        val omittedInCursorNames = ConcurrentHashMap.newKeySet<String>()

        withHarness(
            safDocRenamerOverride = { doc, newName ->
                if (disableRenameFallback.get()) {
                    false
                } else {
                    doc.renameTo(newName)
                }
            },
            safDocDeleterOverride = { doc ->
                val name = doc.name.orEmpty()
                when {
                    name.startsWith(".cdk_bak_") && fakeDeleteAndHideBak.get() -> {
                        hiddenAuxNames += name
                        true
                    }
                    name.startsWith(".cdk_tmp_") && fakeDeleteAndHideTmp.get() -> {
                        hiddenAuxNames += name
                        true
                    }
                    else -> doc.delete()
                }
            },
            safChildrenQueryOpenerOverride = { ctx, _, dir, _, _ ->
                val entries = dir.listFiles()
                    .filter { child ->
                        val cname = child.name.orEmpty()
                        if (cname in hiddenAuxNames) {
                            omittedInCursorNames += cname
                            false
                        } else {
                            true
                        }
                    }
                    .map { SaveToolsController.SafQueriedEntry.fromDocumentFile(it, ctx) }
                entries.iterator() to Closeable {}
            },
        ) { harness ->
            val controller = harness.controller
            val safDoc = DocumentFile.fromFile(safSaveDir)
            val workLocalDir = tmp.newFolder("w8a_m602_local")
            val localSfo = File(workLocalDir, "PARAM.SFO").apply { writeBytes(v2SfoBytes) }
            val localExtra = File(workLocalDir, "EXTRA.DAT").apply { writeBytes(extraBytes) }

            // 1) Caminho renameTo (.cdk_bak_): provedor retorna true sem apagar .cdk_bak_ fisicamente
            //    E omite .cdk_bak_ das listagens subsequentes -> exists() detecta e lança IO_ERROR!
            disableRenameFallback.set(false)
            fakeDeleteAndHideBak.set(true)
            hiddenAuxNames.clear()
            omittedInCursorNames.clear()
            try {
                controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
                fail("Deleção falsa (true) de .cdk_bak_ oculta do cursor subsequente deveria lançar IO_ERROR via exists()")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            } finally {
                assertTrue("Deve ter interceptado deleção falsa de .cdk_bak_", hiddenAuxNames.any { it.startsWith(".cdk_bak_") })
                assertTrue("Cursor subsequente deve ter omitido .cdk_bak_", omittedInCursorNames.any { it.startsWith(".cdk_bak_") })
                assertTrue(".cdk_bak_ físico ainda existia em disco quando exists() barrou", safSaveDir.listFiles()!!.any { it.name.startsWith(".cdk_bak_") })
                fakeDeleteAndHideBak.set(false)
                hiddenAuxNames.clear()
                omittedInCursorNames.clear()
                safSaveDir.listFiles().orEmpty().filter { it.name.startsWith(".cdk_") }.forEach { it.delete() }
                File(safSaveDir, "PARAM.SFO").writeBytes(v1SfoBytes)
            }

            // 2) Caminho fallback por cópia (.cdk_tmp_ em arquivo inédito EXTRA.DAT): provedor retorna true
            //    sem apagar .cdk_tmp_ E omite .cdk_tmp_ da listagem subsequente -> exists() detecta, lança IO_ERROR e limpa EXTRA.DAT!
            disableRenameFallback.set(true)
            fakeDeleteAndHideTmp.set(true)
            hiddenAuxNames.clear()
            omittedInCursorNames.clear()
            try {
                controller.writeLocalFileToSafDir(localExtra, safDoc, "EXTRA.DAT")
                fail("Deleção falsa (true) de .cdk_tmp_ oculta do cursor subsequente (novo arquivo) deveria lançar IO_ERROR via exists()")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            } finally {
                assertTrue("Deve ter interceptado deleção falsa de .cdk_tmp_", hiddenAuxNames.any { it.startsWith(".cdk_tmp_") })
                assertTrue("Cursor subsequente deve ter omitido .cdk_tmp_", omittedInCursorNames.any { it.startsWith(".cdk_tmp_") })
                assertTrue(".cdk_tmp_ físico ainda existia em disco quando exists() barrou", safSaveDir.listFiles()!!.any { it.name.startsWith(".cdk_tmp_") })
                assertFalse("EXTRA.DAT recém-criado deve ser limpo ao falhar no fallback por cópia", File(safSaveDir, "EXTRA.DAT").exists())
                fakeDeleteAndHideTmp.set(false)
                hiddenAuxNames.clear()
                omittedInCursorNames.clear()
                safSaveDir.listFiles().orEmpty().filter { it.name.startsWith(".cdk_") || it.name == "EXTRA.DAT" }.forEach { it.delete() }
            }

            // 3) Caminho fallback por cópia (.cdk_tmp_ em sobrescrita PARAM.SFO): provedor retorna true
            //    sem apagar .cdk_tmp_ E omite .cdk_tmp_ da listagem subsequente -> exists() detecta, restaura original e lança IO_ERROR!
            disableRenameFallback.set(true)
            fakeDeleteAndHideTmp.set(true)
            hiddenAuxNames.clear()
            omittedInCursorNames.clear()
            try {
                controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
                fail("Deleção falsa (true) de .cdk_tmp_ oculta do cursor subsequente (sobrescrita) deveria lançar IO_ERROR via exists()")
            } catch (err: SaveKitException) {
                assertEquals(SaveErrorCode.IO_ERROR, err.code)
            } finally {
                assertTrue("Cursor subsequente deve ter omitido .cdk_tmp_ na sobrescrita", omittedInCursorNames.any { it.startsWith(".cdk_tmp_") })
                fakeDeleteAndHideTmp.set(false)
                hiddenAuxNames.clear()
                omittedInCursorNames.clear()
            }
            assertArrayEquals("Original deve ser restaurado quando exists() rejeita .cdk_tmp_ residual", v1SfoBytes, File(safSaveDir, "PARAM.SFO").readBytes())
            safSaveDir.listFiles().orEmpty().filter { it.name.startsWith(".cdk_") }.forEach { it.delete() }

            // 4) Controle positivo: com deleção real, ambos os caminhos passam na checagem de exists() sem resíduos.
            disableRenameFallback.set(false)
            controller.writeLocalFileToSafDir(localSfo, safDoc, "PARAM.SFO")
            assertArrayEquals(v2SfoBytes, File(safSaveDir, "PARAM.SFO").readBytes())
            disableRenameFallback.set(true)
            controller.writeLocalFileToSafDir(localExtra, safDoc, "EXTRA.DAT")
            assertArrayEquals(extraBytes, File(safSaveDir, "EXTRA.DAT").readBytes())
            assertTrue(safSaveDir.listFiles()!!.none { it.name.startsWith(".cdk_") })
        }
    }

    private fun buildSyntheticSfoBytesWithoutSavedataDir(title: String): ByteArray {
        data class SfoSpec(val key: String, val fmt: Int, val len: Int, val cap: Int, val raw: ByteArray)
        fun utf8(key: String, value: String, cap: Int): SfoSpec {
            val raw = ByteArray(cap)
            val enc = value.toByteArray(Charsets.UTF_8)
            enc.copyInto(raw, 0)
            return SfoSpec(key, 0x0204, enc.size + 1, cap, raw)
        }
        fun i32(key: String, v: Int): SfoSpec {
            val raw = ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(v).array()
            return SfoSpec(key, 0x0404, 4, 4, raw)
        }
        val entries = listOf(
            i32("ATTRIBUTE", 0),
            utf8("CATEGORY", "SD", 4),
            utf8("DETAIL", "No SAVEDATA_DIRECTORY", 64),
            utf8("SUB_TITLE", "Direct SAF", 64),
            utf8("TITLE", title, 64),
        )
        val keyTable = ByteArrayOutputStream()
        val keyOffsets = IntArray(entries.size)
        entries.forEachIndexed { idx, e ->
            keyOffsets[idx] = keyTable.size()
            keyTable.write((e.key + "\u0000").toByteArray(Charsets.US_ASCII))
        }
        while (keyTable.size() % 4 != 0) keyTable.write(0)
        val keyBytes = keyTable.toByteArray()
        val keysStart = 20 + entries.size * 16
        val dataStart = keysStart + keyBytes.size
        val out = ByteArray(dataStart + entries.sumOf { it.cap })
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        buf.putInt(0, 0x46535000)
        buf.putInt(4, 0x00000101)
        buf.putInt(8, keysStart)
        buf.putInt(12, dataStart)
        buf.putInt(16, entries.size)
        keyBytes.copyInto(out, keysStart)
        var rel = 0
        entries.forEachIndexed { idx, e ->
            val pos = 20 + idx * 16
            buf.putShort(pos, keyOffsets[idx].toShort())
            buf.putShort(pos + 2, e.fmt.toShort())
            buf.putInt(pos + 4, e.len)
            buf.putInt(pos + 8, e.cap)
            buf.putInt(pos + 12, rel)
            e.raw.copyInto(out, dataStart + rel)
            rel += e.cap
        }
        return out
    }

    // =========================================================================
    // Test Harness & Synthetic Fixtures (100% Clean-Room, Loopback Only)
    // =========================================================================

    private class ControllerTestHarness(
        val controller: SaveToolsController,
        val vault: SaveVaultBackend,
        val store: InMemoryPkgPreferencesStore,
        val cacheDir: File,
    )

    private suspend fun withHarness(
        ftpPortOverride: Int? = null,
        httpGetTransportOverride: (suspend (ConsoleProfile, String) -> Pair<Int, String>)? = null,
        safRootMap: Map<String, File> = emptyMap(),
        safTreeResolverOverride: ((String) -> DocumentFile?)? = null,
        onSafInputOpened: ((DocumentFile) -> Unit)? = null,
        safOutputOpenerOverride: ((DocumentFile, File) -> OutputStream?)? = null,
        safFileCreatorOverride: ((DocumentFile, String, File) -> DocumentFile?)? = null,
        safDocRenamerOverride: ((DocumentFile, String) -> Boolean)? = null,
        safChildrenQueryOpenerOverride: ((
            Context,
            Uri?,
            DocumentFile,
            CancellationSignal?,
            ((() -> Unit) -> Unit),
        ) -> Pair<Iterator<SaveToolsController.SafQueriedEntry>, Closeable>?)? = null,
        vaultOverride: SaveVaultBackend? = null,
        thumbnailDecoder: ((ByteArray, Int) -> Bitmap?)? = null,
        safDocDeleterOverride: ((DocumentFile) -> Boolean)? = null,
        block: suspend (ControllerTestHarness) -> Unit,
    ) {
        val filesDir = tmp.newFolder()
        val cacheDir = tmp.newFolder()
        val outDir = tmp.newFolder()
        val journalDir = tmp.newFolder()
        val testContext = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
            override fun getCacheDir(): File = cacheDir
        }
        val store = InMemoryPkgPreferencesStore()
        store.updatePreferences { it.copy(defaultOutputDir = outDir.absolutePath) }
        val vault: SaveVaultBackend = vaultOverride ?: InMemorySaveProfileVault()
        val fileFieldByDocClass = ConcurrentHashMap<Class<*>, Field>()

        fun extractRawFile(doc: DocumentFile): File {
            val field = fileFieldByDocClass.computeIfAbsent(doc.javaClass) { cls ->
                cls.getDeclaredField("mFile").apply { isAccessible = true }
            }
            return field.get(doc) as File
        }

        val testSafFileCreator: (DocumentFile, String, String) -> DocumentFile? = { dir, _, exactName ->
            val parentDir = extractRawFile(dir)
            if (safFileCreatorOverride != null) {
                safFileCreatorOverride.invoke(dir, exactName, parentDir)
            } else {
                val target = SavePathSafety.resolve(parentDir, exactName)
                runCatching {
                    Files.newOutputStream(
                        target.toPath(),
                        java.nio.file.StandardOpenOption.CREATE_NEW,
                        java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS,
                    ).close()
                    dir.findFile(exactName)
                }.getOrNull()
            }
        }
        val testStringResolver: (Int, Array<out Any>) -> String = { resId, args ->
            when (resId) {
                dev.celldroid.kit.R.string.save_lib_verify_summary ->
                    String.format(Locale.US, "PFD: %1\$d ok, %2\$d fail, %3\$d incomplete", *args)
                dev.celldroid.kit.R.string.save_msg_done ->
                    String.format(Locale.US, "Done: %1\$s", *args)
                else -> "localized"
            }
        }
        val testOutputOpener: (android.content.Context, DocumentFile) -> OutputStream? = { _, doc ->
            val raw = extractRawFile(doc)
            if (safOutputOpenerOverride != null) {
                safOutputOpenerOverride.invoke(doc, raw)
            } else {
                raw.outputStream()
            }
        }
        val testTreeResolver: (Context, Uri?, String) -> DocumentFile? = { _, _, key ->
            safTreeResolverOverride?.invoke(key) ?: safRootMap[key]?.let(DocumentFile::fromFile)
        }
        val testRenamer: (DocumentFile, String) -> Boolean = { doc, newName ->
            if (safDocRenamerOverride != null) {
                safDocRenamerOverride.invoke(doc, newName)
            } else {
                doc.renameTo(newName)
            }
        }
        val testDeleter: (DocumentFile) -> Boolean = { doc ->
            if (safDocDeleterOverride != null) {
                safDocDeleterOverride.invoke(doc)
            } else {
                doc.delete()
            }
        }
        val testQueryOpener: (
            Context,
            Uri?,
            DocumentFile,
            CancellationSignal?,
            ((() -> Unit) -> Unit),
        ) -> Pair<Iterator<SaveToolsController.SafQueriedEntry>, Closeable>? = { ctx, treeUri, dir, sig, reg ->
            if (safChildrenQueryOpenerOverride != null) {
                safChildrenQueryOpenerOverride.invoke(ctx, treeUri, dir, sig, reg)
            } else {
                SaveToolsController.openSafChildrenCursorDefault(ctx, treeUri, dir, sig, reg)
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val controller = if (thumbnailDecoder != null) {
                SaveToolsController(
                    context = testContext,
                    scope = scope,
                    preferencesStore = store,
                    storageAccessManager = StorageAccessManager(testContext),
                    consoleConnectionManager = ConsoleConnectionManager(context = null, scope = scope),
                    taskCoordinator = PkgTaskCoordinator(scope, store),
                    saveVault = vault,
                    ftpPortOverride = ftpPortOverride,
                    ioDispatcher = Dispatchers.IO,
                    journalDir = journalDir,
                    httpGetTransport = httpGetTransportOverride,
                    safTreeResolver = testTreeResolver,
                    safDocInputOpener = { _, doc ->
                        onSafInputOpened?.invoke(doc)
                        extractRawFile(doc).inputStream()
                    },
                    safDocOutputOpener = testOutputOpener,
                    safFileCreator = testSafFileCreator,
                    stringResolver = testStringResolver,
                    pngThumbnailDecoder = thumbnailDecoder,
                    safDocRenamer = testRenamer,
                    safChildrenQueryOpener = testQueryOpener,
                    safDocDeleter = testDeleter,
                )
            } else {
                SaveToolsController(
                    context = testContext,
                    scope = scope,
                    preferencesStore = store,
                    storageAccessManager = StorageAccessManager(testContext),
                    consoleConnectionManager = ConsoleConnectionManager(context = null, scope = scope),
                    taskCoordinator = PkgTaskCoordinator(scope, store),
                    saveVault = vault,
                    ftpPortOverride = ftpPortOverride,
                    ioDispatcher = Dispatchers.IO,
                    journalDir = journalDir,
                    httpGetTransport = httpGetTransportOverride,
                    safTreeResolver = testTreeResolver,
                    safDocInputOpener = { _, doc ->
                        onSafInputOpened?.invoke(doc)
                        extractRawFile(doc).inputStream()
                    },
                    safDocOutputOpener = testOutputOpener,
                    safFileCreator = testSafFileCreator,
                    stringResolver = testStringResolver,
                    safDocRenamer = testRenamer,
                    safChildrenQueryOpener = testQueryOpener,
                    safDocDeleter = testDeleter,
                )
            }
            block(ControllerTestHarness(controller, vault, store, cacheDir))
        } finally {
            scope.cancel()
        }
    }

    private suspend fun awaitCondition(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(15L)
            }
        }
    }

    private fun allocateTestBitmapOrNull(): Bitmap? = runCatching {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        allocate.invoke(unsafe, Bitmap::class.java) as Bitmap
    }.getOrNull()

    private fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    private fun syntheticPfdKeys(
        secureIds: Map<String, ByteArray>,
        consoleId16: ByteArray = ByteArray(16) { (0x55 + it * 3).toByte() },
    ): PfdKeyMaterial = PfdKeyMaterial(
        sysconManagerKey16 = ByteArray(16) { (0x11 + it * 3).toByte() },
        keygenKey20 = ByteArray(20) { (0x22 + it * 5).toByte() },
        sfoHashKey20 = ByteArray(20) { (0x33 + it * 7).toByte() },
        discHashKey20 = ByteArray(20) { (0x44 + it * 9).toByte() },
        consoleId16 = consoleId16,
        authId8 = ByteArray(8) { (0x66 + it * 11).toByte() },
        entryPaddingConstants4 = ByteArray(4) { (0x0B + it * 2).toByte() },
        secureFileIdsByPrefix = secureIds,
    )

    private fun populateVaultWithSyntheticPfdKeys(vault: SaveProfileVault, keys: PfdKeyMaterial) {
        vault.putFormatKey(SaveKeySlot.PFD_SYSCON_MANAGER_16, keys.sysconManagerKey16)
        vault.putFormatKey(SaveKeySlot.PFD_KEYGEN_20, keys.keygenKey20)
        vault.putFormatKey(SaveKeySlot.PFD_SFO_HASH_20, keys.sfoHashKey20)
        keys.discHashKey20?.let { vault.putFormatKey(SaveKeySlot.PFD_DISC_HASH_20, it) }
        keys.entryPaddingConstants4?.let { vault.putFormatKey(SaveKeySlot.PFD_ENTRY_PAD_4, it) }
        keys.authId8?.let { vault.putFormatKey(SaveKeySlot.PFD_AUTH_ID_8, it) }
        for ((prefix, secret) in keys.secureFileIdsByPrefix) {
            vault.putSecureFileId(prefix, secret)
            secret.fill(0)
        }
    }

    private fun createSyntheticSaveInDir(
        parent: File,
        folderName: String,
        title: String,
        subTitle: String,
        pfdVersion: Int?,
        copyProtected: Boolean,
        accountIdAscii: String?,
        psid16: ByteArray?,
        keys: PfdKeyMaterial?,
        mtimeMs: Long,
        includeIcon0: Boolean,
    ): File {
        val sfoBytes = buildSyntheticSfoBytes(
            dirName = folderName,
            title = title,
            subTitle = subTitle,
            copyProtected = copyProtected,
            accountIdAscii = accountIdAscii,
            psid16 = psid16,
        )
        val iconBytes = ByteArray(128) { idx ->
            when (idx) {
                0 -> 0x89.toByte()
                1 -> 0x50
                2 -> 0x4E
                3 -> 0x47
                4 -> 0x0D
                5 -> 0x0A
                6 -> 0x1A
                7 -> 0x0A
                else -> (idx and 0x7F).toByte()
            }
        }
        val payloadPlain = ByteArray(1_024) { idx -> ((idx * 29 + folderName.hashCode()) and 0xFF).toByte() }
        val finalDir = File(parent, folderName)

        if (pfdVersion != null && keys != null) {
            val plainTemp = File(tmp.newFolder(), folderName).apply { mkdirs() }
            File(plainTemp, "PARAM.SFO").writeBytes(sfoBytes)
            File(plainTemp, "SAVEDATA.DAT").writeBytes(payloadPlain)
            if (includeIcon0) {
                File(plainTemp, "ICON0.PNG").writeBytes(iconBytes)
            }
            SavePfdEngine.encryptAndUpdatePfd(
                sourceDir = plainTemp,
                destDir = finalDir,
                keys = keys,
                protectedFileNames = setOf("SAVEDATA.DAT"),
                version = pfdVersion,
            )
        } else {
            finalDir.mkdirs()
            File(finalDir, "PARAM.SFO").writeBytes(sfoBytes)
            File(finalDir, "SAVEDATA.DAT").writeBytes(payloadPlain)
            if (includeIcon0) {
                File(finalDir, "ICON0.PNG").writeBytes(iconBytes)
            }
        }

        finalDir.listFiles().orEmpty().forEach { it.setLastModified(mtimeMs) }
        finalDir.setLastModified(mtimeMs)
        return finalDir
    }

    private fun buildSyntheticSfoBytes(
        dirName: String,
        title: String,
        subTitle: String = "Slot 1",
        copyProtected: Boolean = false,
        userId: Int = 1,
        accountIdAscii: String? = null,
        psid16: ByteArray? = null,
    ): ByteArray {
        data class SfoSpec(val key: String, val fmt: Int, val len: Int, val cap: Int, val raw: ByteArray)

        val params = ByteArray(1024)
        val pb = ByteBuffer.wrap(params).order(LITTLE_ENDIAN)
        pb.putInt(0x18, userId)
        psid16?.copyInto(params, 0x1C)
        pb.putInt(0x2C, userId)
        accountIdAscii?.toByteArray(Charsets.US_ASCII)?.copyInto(params, 0x30)

        val accountTop = ByteArray(16)
        accountIdAscii?.toByteArray(Charsets.US_ASCII)?.copyInto(accountTop, 0)

        fun utf8(key: String, value: String, cap: Int): SfoSpec {
            val raw = ByteArray(cap)
            val enc = value.toByteArray(Charsets.UTF_8)
            enc.copyInto(raw, 0)
            return SfoSpec(key, 0x0204, enc.size + 1, cap, raw)
        }

        fun i32(key: String, v: Int): SfoSpec {
            val raw = ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(v).array()
            return SfoSpec(key, 0x0404, 4, 4, raw)
        }

        val dirCap = maxOf(64, ((dirName.toByteArray(Charsets.UTF_8).size + 1 + 3) / 4) * 4)
        val entries = listOf(
            SfoSpec("ACCOUNT_ID", 0x0004, 16, 16, accountTop),
            i32("ATTRIBUTE", if (copyProtected) 1 else 0),
            utf8("CATEGORY", "SD", 4),
            utf8("DETAIL", "Synthetic test detail", 64),
            SfoSpec("PARAMS", 0x0004, 1024, 1024, params),
            i32("PARENTAL_LEVEL", 3),
            utf8("SAVEDATA_DIRECTORY", dirName, dirCap),
            utf8("SUB_TITLE", subTitle, 64),
            utf8("TITLE", title, 64),
        )

        val keyTable = ByteArrayOutputStream()
        val keyOffsets = IntArray(entries.size)
        entries.forEachIndexed { idx, e ->
            keyOffsets[idx] = keyTable.size()
            keyTable.write((e.key + "\u0000").toByteArray(Charsets.US_ASCII))
        }
        while (keyTable.size() % 4 != 0) keyTable.write(0)
        val keyBytes = keyTable.toByteArray()

        val keysStart = 20 + entries.size * 16
        val dataStart = keysStart + keyBytes.size
        val out = ByteArray(dataStart + entries.sumOf { it.cap })
        val buf = ByteBuffer.wrap(out).order(LITTLE_ENDIAN)
        buf.putInt(0, 0x46535000)
        buf.putInt(4, 0x00000101)
        buf.putInt(8, keysStart)
        buf.putInt(12, dataStart)
        buf.putInt(16, entries.size)
        keyBytes.copyInto(out, keysStart)

        var rel = 0
        entries.forEachIndexed { idx, e ->
            val pos = 20 + idx * 16
            buf.putShort(pos, keyOffsets[idx].toShort())
            buf.putShort(pos + 2, e.fmt.toShort())
            buf.putInt(pos + 4, e.len)
            buf.putInt(pos + 8, e.cap)
            buf.putInt(pos + 12, rel)
            e.raw.copyInto(out, dataStart + rel)
            rel += e.cap
        }
        return out
    }

    private fun buildSyntheticXRegistrySys(accountIdsByUser: Map<String, String>): ByteArray {
        val total = 0x10400
        val out = ByteArray(total)
        val buf = ByteBuffer.wrap(out).order(BIG_ENDIAN)
        buf.putInt(0, -0x43525244) // 0xBCADADBC

        var keyCursor = 0x20
        var dataCursor = 0x10000
        for ((uid, acctHex16) in accountIdsByUser) {
            val keyPath = "/setting/user/$uid/npaccount/accountid".toByteArray(Charsets.US_ASCII)
            val keyStart = keyCursor
            keyPath.copyInto(out, keyStart)
            out[keyStart + keyPath.size] = 0
            keyCursor += keyPath.size + 4

            val valBytes = acctHex16.toByteArray(Charsets.US_ASCII)
            buf.putShort(dataCursor, 0x0000)
            buf.putShort(dataCursor + 2, keyStart.toShort())
            buf.putShort(dataCursor + 4, (valBytes.size + 1).toShort())
            out[dataCursor + 6] = 0x02
            valBytes.copyInto(out, dataCursor + 7)
            out[dataCursor + 7 + valBytes.size] = 0
            dataCursor += 7 + valBytes.size + 2
        }
        buf.putShort(dataCursor, 0xAABB.toShort())
        buf.putShort(dataCursor + 2, 0xCCDD.toShort())
        return out
    }

    /** Servidor HTTP loopback mínimo simulando `/setidps...` e `/admin...` do webMAN MOD. */
    private class FakeLoopbackHttpServer(
        private val requireAdminUnlock: Boolean,
        private val adminPwd: String,
        private val idps1: String,
        private val idps2: String,
        private val psid1: String,
        private val psid2: String,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        private val adminEnabled = AtomicBoolean(!requireAdminUnlock)

        val port: Int get() = serverSocket.localPort
        val adminEnableHits = AtomicInteger(0)
        val connectionHeaders = CopyOnWriteArrayList<String>()

        private val thread = Thread({
            while (!closed.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                handleHttpClient(client)
            }
        }, "fake-loopback-http").apply {
            isDaemon = true
            start()
        }

        private fun handleHttpClient(socket: Socket) {
            socket.use { s ->
                s.soTimeout = 3_000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val reqLine = reader.readLine() ?: return
                val pathAndQuery = reqLine.split(' ').getOrNull(1).orEmpty()
                while (true) {
                    val hdr = reader.readLine() ?: break
                    if (hdr.isEmpty()) break
                    if (hdr.startsWith("Connection:", ignoreCase = true)) {
                        connectionHeaders += hdr.substringAfter(':').trim()
                    }
                }

                val (code, body) = when {
                    pathAndQuery.contains("enable&pwd=") -> {
                        val pwd = pathAndQuery.substringAfter("pwd=")
                        if (pwd == adminPwd) {
                            adminEnabled.set(true)
                            adminEnableHits.incrementAndGet()
                            200 to "ADMIN Enabled"
                        } else {
                            400 to "400 ADMIN Invalid password"
                        }
                    }
                    pathAndQuery.contains("setidps") -> {
                        if (!adminEnabled.get()) {
                            400 to "400 ADMIN Disabled"
                        } else {
                            val html = buildString {
                                append("<html><body><form>")
                                append("""<input name="idps1" value="$idps1">""")
                                append("""<input name="idps2" value="$idps2">""")
                                append("""<input name="psid1" value="$psid1">""")
                                append("""<input name="psid2" value="$psid2">""")
                                append("</form></body></html>")
                            }
                            200 to html
                        }
                    }
                    else -> 404 to "Not Found"
                }

                val bodyBytes = body.toByteArray(Charsets.UTF_8)
                val statusText = if (code == 200) "OK" else "Bad Request"
                val header = "HTTP/1.1 $code $statusText\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${bodyBytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                val out = s.getOutputStream()
                out.write(header.toByteArray(Charsets.US_ASCII))
                out.write(bodyBytes)
                out.flush()
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { serverSocket.close() }
                runCatching { thread.join(1_500) }
            }
        }
    }

    /** Servidor FTP loopback mínimo compatível com `PASV`/`MLSD`/`SIZE`/`RETR` somente leitura. */
    private class FakeLoopbackFtpServer(
        val existingDirs: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        private val stallRetrPath: String? = null,
        private val shouldStallRetr: () -> Boolean = { false },
        private val onRetrStalled: (() -> Unit)? = null,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        private val activeSockets = CopyOnWriteArrayList<Closeable>()

        val port: Int get() = serverSocket.localPort
        val commands = CopyOnWriteArrayList<String>()
        val retrievedResolvedPaths = CopyOnWriteArrayList<String>()
        val storedFiles = ConcurrentHashMap<String, ByteArray>()
        val failRetrPaths: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val disableSizeCommand = AtomicBoolean(false)
        val disableMlsdCommand = AtomicBoolean(false)
        @Volatile
        var customMlsdHandler: ((String, Socket) -> Boolean)? = null
        @Volatile
        var customListHandler: ((String, Socket) -> Boolean)? = null
        @Volatile
        var onBeforeMlsd: ((String) -> Unit)? = null
        @Volatile
        var onBeforeRetrTransfer: ((String) -> Unit)? = null

        private val thread = Thread({
            while (!closed.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                activeSockets += client
                Thread({ handleFtpClient(client) }, "fake-ftp-conn").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "fake-loopback-ftp").apply {
            isDaemon = true
            start()
        }

        private fun handleFtpClient(socket: Socket) {
            var currentDir = "/"
            var dataServer: ServerSocket? = null
            var acceptedData: Socket? = null

            fun closeData() {
                runCatching { acceptedData?.close() }
                acceptedData = null
                runCatching { dataServer?.close() }
                dataServer = null
            }

            try {
                socket.soTimeout = 5_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

                fun reply(line: String) {
                    writer.write(line)
                    writer.write("\r\n")
                    writer.flush()
                }

                reply("220 Loopback FTP Ready")
                while (!closed.get()) {
                    val line = reader.readLine() ?: break
                    commands += line
                    val verb = line.substringBefore(' ').uppercase(Locale.ROOT)
                    val arg = if (' ' in line) line.substringAfter(' ') else ""
                    when (verb) {
                        "USER" -> reply("331 Password required")
                        "PASS" -> reply("230 Logged in")
                        "TYPE" -> reply("200 Type binary")
                        "CWD" -> {
                            val target = resolvePath(currentDir, arg)
                            if (target == "/" || target in existingDirs) {
                                currentDir = target
                                reply("250 OK")
                            } else {
                                reply("550 Directory not found")
                            }
                        }
                        "EPSV" -> reply("202 EPSV not used")
                        "PASV" -> {
                            closeData()
                            val ds = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).also { activeSockets += it }
                            dataServer = ds
                            val p = ds.localPort
                            reply("227 Entering Passive Mode (127,0,0,1,${(p shr 8) and 0xFF},${p and 0xFF})")
                            ds.soTimeout = 3_000
                            acceptedData = ds.accept().also { activeSockets += it }
                        }
                        "SIZE" -> {
                            if (disableSizeCommand.get()) {
                                reply("502 SIZE disabled")
                            } else {
                                val target = resolvePath(currentDir, arg)
                                val bytes = storedFiles[target]
                                if (bytes != null) reply("213 ${bytes.size}") else reply("550 File missing")
                            }
                        }
                        "MLSD" -> {
                            val conn = acceptedData ?: dataServer?.accept()?.also { activeSockets += it }
                            if (disableMlsdCommand.get()) {
                                closeData()
                                reply("502 MLSD disabled")
                            } else if (conn == null) {
                                reply("425 No data connection")
                            } else {
                                val dir = if (arg.isBlank()) currentDir else resolvePath(currentDir, arg)
                                onBeforeMlsd?.invoke(dir)
                                if (dir != "/" && dir !in existingDirs) {
                                    closeData()
                                    reply("550 Directory missing")
                                } else {
                                    reply("150 Opening MLSD")
                                    val custom = customMlsdHandler
                                    if (custom != null && custom(dir, conn)) {
                                        closeData()
                                        reply("226 MLSD complete")
                                    } else {
                                        val prefix = if (dir == "/") "/" else "$dir/"
                                        val childDirs = existingDirs
                                            .filter { it != dir && it.startsWith(prefix) }
                                            .map { it.removePrefix(prefix).substringBefore('/') }
                                            .filter { it.isNotEmpty() }
                                            .toSortedSet()
                                        val childFiles = storedFiles.entries
                                            .filter { (k, _) -> k.startsWith(prefix) && '/' !in k.removePrefix(prefix) }
                                            .sortedBy { it.key }
                                        conn.use { dataSock ->
                                            val out = BufferedWriter(OutputStreamWriter(dataSock.getOutputStream(), Charsets.UTF_8))
                                            out.write("type=cdir;sizd=0;modify=20261220120000; .\r\n")
                                            out.write("type=pdir;sizd=0;modify=20261220120000; ..\r\n")
                                            for (d in childDirs) {
                                                out.write("type=dir;sizd=0;modify=20261220120000; $d\r\n")
                                            }
                                            for ((k, b) in childFiles) {
                                                out.write("type=file;size=${b.size};modify=20261220120000; ${k.removePrefix(prefix)}\r\n")
                                            }
                                            out.flush()
                                        }
                                        closeData()
                                        reply("226 MLSD complete")
                                    }
                                }
                            }
                        }
                        "LIST" -> {
                            val conn = acceptedData ?: dataServer?.accept()?.also { activeSockets += it }
                            if (conn == null) {
                                reply("425 No data connection")
                            } else {
                                val dir = if (arg.isBlank()) currentDir else resolvePath(currentDir, arg)
                                if (dir != "/" && dir !in existingDirs) {
                                    closeData()
                                    reply("550 Directory missing")
                                } else {
                                    reply("150 Opening LIST")
                                    val custom = customListHandler
                                    if (custom != null && custom(dir, conn)) {
                                        closeData()
                                        reply("226 LIST complete")
                                    } else {
                                        val prefix = if (dir == "/") "/" else "$dir/"
                                        val childDirs = existingDirs
                                            .filter { it != dir && it.startsWith(prefix) }
                                            .map { it.removePrefix(prefix).substringBefore('/') }
                                            .filter { it.isNotEmpty() }
                                            .toSortedSet()
                                        val childFiles = storedFiles.entries
                                            .filter { (k, _) -> k.startsWith(prefix) && '/' !in k.removePrefix(prefix) }
                                            .sortedBy { it.key }
                                        conn.use { dataSock ->
                                            val out = BufferedWriter(OutputStreamWriter(dataSock.getOutputStream(), Charsets.UTF_8))
                                            out.write("total ${childDirs.size + childFiles.size}\r\n")
                                            for (d in childDirs) {
                                                out.write("drwxr-xr-x 2 root root 0 Dec 20 12:00 $d\r\n")
                                            }
                                            for ((k, b) in childFiles) {
                                                out.write("-rw-r--r-- 1 root root ${b.size} Dec 20 12:00 ${k.removePrefix(prefix)}\r\n")
                                            }
                                            out.flush()
                                        }
                                        closeData()
                                        reply("226 LIST complete")
                                    }
                                }
                            }
                        }
                        "RETR" -> {
                            val conn = acceptedData ?: dataServer?.accept()?.also { activeSockets += it }
                            val key = resolvePath(currentDir, arg)
                            retrievedResolvedPaths += key
                            if (conn == null) {
                                reply("425 No data connection")
                            } else if (key in failRetrPaths) {
                                closeData()
                                reply("426 Connection closed; transfer aborted")
                            } else if (stallRetrPath != null && key == stallRetrPath && shouldStallRetr()) {
                                reply("150 Opening stalled stream")
                                onRetrStalled?.invoke()
                                while (!closed.get() && !socket.isClosed) {
                                    if (reader.readLine() == null) break
                                }
                                break
                            } else {
                                val bytes = storedFiles[key]
                                if (bytes == null) {
                                    closeData()
                                    reply("550 File Error \"$key\"")
                                } else {
                                    reply("150 Opening binary data")
                                    onBeforeRetrTransfer?.invoke(key)
                                    conn.use { ds ->
                                        ds.getOutputStream().write(bytes)
                                        ds.getOutputStream().flush()
                                    }
                                    closeData()
                                    reply("226 Transfer complete")
                                }
                            }
                        }
                        "QUIT" -> {
                            reply("221 Bye")
                            break
                        }
                        else -> reply("502 Unsupported")
                    }
                }
            } catch (_: Exception) {
                // Socket closed during teardown or cancellation test.
            } finally {
                closeData()
                runCatching { socket.close() }
            }
        }

        private fun resolvePath(cwd: String, rawArg: String): String {
            val clean = rawArg.trim()
            val joined = if (clean.startsWith('/')) clean else if (cwd == "/") "/$clean" else "$cwd/$clean"
            val stack = ArrayDeque<String>()
            for (seg in joined.split('/')) {
                when {
                    seg.isEmpty() || seg == "." -> Unit
                    seg == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                    else -> stack.addLast(seg)
                }
            }
            return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                runCatching { serverSocket.close() }
                activeSockets.forEach { runCatching { it.close() } }
                runCatching { thread.join(1_500) }
            }
        }
    }
}

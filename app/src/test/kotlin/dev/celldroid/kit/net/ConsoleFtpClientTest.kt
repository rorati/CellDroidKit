package dev.celldroid.kit.net

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConsoleFtpClientTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun folderConstantsExposeExpectedRemotePaths() {
        assertEquals("/dev_hdd0/PS3ISO", ConsoleIsoFtpFolder.PS3ISO.remotePath)
        assertEquals("/dev_hdd0/PS2ISO", ConsoleIsoFtpFolder.PS2ISO.remotePath)
        assertEquals("/dev_hdd0/PSXISO", ConsoleIsoFtpFolder.PSXISO.remotePath)
        assertEquals("/dev_hdd0/PSPISO", ConsoleIsoFtpFolder.PSPISO.remotePath)
        assertEquals("/dev_hdd0/BDISO", ConsoleIsoFtpFolder.BDISO.remotePath)
        assertEquals("/dev_hdd0/DVDISO", ConsoleIsoFtpFolder.DVDISO.remotePath)
        assertEquals("/dev_hdd0/tmp/wmtmp", ConsoleFtpClient.WMTMP_DIR)
        assertEquals("/dev_hdd0/tmp/wmtmp", ConsoleIsoFtpFolder.WMTMP_DIR)
    }

    @Test
    fun uploadsSingleFileUsingPasvFallbackMkdAndQuit() = runBlocking {
        FakeLoopbackFtpServer(
            supportEpsv = false,
            existingDirs = mutableSetOf("/dev_hdd0"),
        ).use { server ->
            val payload = ByteArray(150_000) { idx -> ((idx * 31) and 0xFF).toByte() }
            val isoFile = File(tmp.root, "game.iso").apply { writeBytes(payload) }

            val progressEvents = mutableListOf<FtpProgress>()
            val client = ConsoleFtpClient()
            val result = client.uploadFiles(
                config = FtpTargetConfig(
                    host = "127.0.0.1",
                    port = server.port,
                    remoteDir = ConsoleIsoFtpFolder.PS3ISO.remotePath,
                ),
                files = listOf(FtpUploadItem.fromFile(isoFile)),
                onProgress = { progressEvents += it },
            )

            assertEquals(listOf("game.iso"), result.uploadedFiles)
            assertEquals(payload.size.toLong(), result.totalBytesSent)
            assertEquals("/dev_hdd0/PS3ISO", result.remoteDir)
            assertArrayEquals(payload, server.storedFiles["/dev_hdd0/PS3ISO/game.iso"])

            assertTrue("Expected USER command", server.commands.contains("USER anonymous"))
            assertTrue("Expected PASS command", server.commands.contains("PASS celldroidkit@local"))
            assertTrue("Expected TYPE I command", server.commands.contains("TYPE I"))
            assertTrue("Expected MKD command", server.commands.contains("MKD /dev_hdd0/PS3ISO"))
            assertTrue("Expected PASV fallback command", server.commands.contains("PASV"))
            assertTrue("Expected STOR command", server.commands.any { it.startsWith("STOR .cdk_tmp_") })
            assertTrue(server.commands.contains("SIZE game.iso"))
            assertTrue(server.commands.any { it.startsWith("RNFR .cdk_tmp_") })
            assertTrue(server.commands.contains("RNTO game.iso"))
            assertTrue("Expected QUIT command", server.commands.contains("QUIT"))

            assertTrue(progressEvents.size >= 3)
            assertEquals(0L, progressEvents.first().bytesSent)
            assertEquals(payload.size.toLong(), progressEvents.last().bytesSent)
            assertEquals(payload.size.toLong(), progressEvents.last().totalBytes)
            assertEquals("game.iso", progressEvents.last().fileName)
            for (i in 1 until progressEvents.size) {
                assertTrue(progressEvents[i].bytesSent >= progressEvents[i - 1].bytesSent)
            }
        }
    }

    @Test
    fun uploadsMultiFileIsoAndSidecarsWithAccurateProgressAndMkd550Tolerance() = runBlocking {
        FakeLoopbackFtpServer(
            supportEpsv = true,
            existingDirs = mutableSetOf("/dev_hdd0"),
            mkdAlwaysReturns550AndCreatesDir = true,
        ).use { server ->
            val isoBytes = ByteArray(140_000) { (it and 0x7F).toByte() }
            val coverBytes = ByteArray(8_192) { ((it * 7) and 0xFF).toByte() }
            val cfgBytes = "CONFIG_DATA_01".encodeToByteArray()

            val items = listOf(
                FtpUploadItem(
                    remoteFileName = "title.iso",
                    sizeBytes = isoBytes.size.toLong(),
                    openInputStream = { ByteArrayInputStream(isoBytes) },
                ),
                FtpUploadItem(
                    remoteFileName = "title.JPG",
                    sizeBytes = coverBytes.size.toLong(),
                    remoteDir = ConsoleFtpClient.WMTMP_DIR,
                    openInputStream = { ByteArrayInputStream(coverBytes) },
                ),
                FtpUploadItem(
                    remoteFileName = "title.iso.CONFIG",
                    sizeBytes = cfgBytes.size.toLong(),
                    openInputStream = { ByteArrayInputStream(cfgBytes) },
                ),
            )

            val events = mutableListOf<FtpProgress>()
            val totalExpected = (isoBytes.size + coverBytes.size + cfgBytes.size).toLong()
            val result = ConsoleFtpClient().uploadFiles(
                config = FtpTargetConfig(
                    host = "127.0.0.1",
                    port = server.port,
                    username = "console",
                    password = "secret",
                    remoteDir = ConsoleIsoFtpFolder.PS2ISO.remotePath,
                ),
                files = items,
                onProgress = { events += it },
            )

            assertEquals(listOf("title.iso", "title.JPG", "title.iso.CONFIG"), result.uploadedFiles)
            assertEquals(totalExpected, result.totalBytesSent)
            assertArrayEquals(isoBytes, server.storedFiles["/dev_hdd0/PS2ISO/title.iso"])
            assertArrayEquals(coverBytes, server.storedFiles["/dev_hdd0/tmp/wmtmp/title.JPG"])
            assertArrayEquals(cfgBytes, server.storedFiles["/dev_hdd0/PS2ISO/title.iso.CONFIG"])
            assertTrue(server.commands.contains("USER console"))
            assertTrue(server.commands.contains("PASS secret"))
            assertTrue(server.commands.contains("EPSV"))

            assertEquals(totalExpected, events.last().bytesSent)
            assertEquals(totalExpected, events.last().totalBytes)
            assertEquals(2, events.last().fileIndex)
            assertEquals(3, events.last().totalFiles)
            assertEquals(cfgBytes.size.toLong(), events.last().fileBytesSent)
            assertEquals(cfgBytes.size.toLong(), events.last().fileTotalBytes)
            assertTrue(events.any { it.fileName == "title.iso" })
            assertTrue(events.any { it.fileName == "title.JPG" })
            assertTrue(events.any { it.fileName == "title.iso.CONFIG" })
        }
    }

    @Test
    fun rejectsCrlfInjectionAndPathTraversalInInputs() = runBlocking {
        val client = ConsoleFtpClient()
        val baseConfig = FtpTargetConfig(host = "127.0.0.1", port = 2121)

        val badNames = listOf(
            "game.iso\r\nDELE other.iso",
            "game.iso\nQUIT",
            "game\u0000.iso",
            "game\u007F.iso",
        )
        for (badName in badNames) {
            assertFtpError(FtpErrorCode.INVALID_INPUT) {
                client.uploadFiles(
                    config = baseConfig,
                    files = listOf(
                        FtpUploadItem(badName, 4L) { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) },
                    ),
                )
            }
        }

        val badPaths = listOf(
            "../evil.iso",
            "sub/game.iso",
            "sub\\game.iso",
            "/abs.iso",
            "..",
            ".",
            "a..b.iso",
        )
        for (badPath in badPaths) {
            assertFtpError(FtpErrorCode.INVALID_REMOTE_PATH) {
                client.uploadFiles(
                    config = baseConfig,
                    files = listOf(
                        FtpUploadItem(badPath, 4L) { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) },
                    ),
                )
            }
        }

        assertFtpError(FtpErrorCode.INVALID_INPUT) {
            client.uploadFiles(
                config = baseConfig.copy(username = "anon\r\nQUIT"),
                files = emptyList(),
            )
        }
        assertFtpError(FtpErrorCode.INVALID_INPUT) {
            client.uploadFiles(
                config = baseConfig.copy(password = "pass\n"),
                files = emptyList(),
            )
        }
        assertFtpError(FtpErrorCode.INVALID_INPUT) {
            client.uploadFiles(
                config = baseConfig.copy(remoteDir = "/dev_hdd0/PS3ISO\r\nCWD /"),
                files = emptyList(),
            )
        }
        assertFtpError(FtpErrorCode.INVALID_REMOTE_PATH) {
            client.uploadFiles(
                config = baseConfig.copy(remoteDir = "/dev_hdd0/../etc"),
                files = emptyList(),
            )
        }
    }

    @Test
    fun rejectsNonLocalIpAddressesAndAcceptsLocalRanges() = runBlocking {
        val publicHosts = listOf("8.8.8.8", "1.1.1.1", "0.0.0.0", "224.0.0.1")
        val client = ConsoleFtpClient()
        for (host in publicHosts) {
            assertFtpError(FtpErrorCode.NON_LOCAL_HOST) {
                client.uploadFiles(
                    config = FtpTargetConfig(host = host, port = 21),
                    files = emptyList(),
                )
            }
        }

        // Mixed DNS resolution containing both private and public address must be rejected.
        val mixedResolverClient = ConsoleFtpClient(
            hostResolver = {
                arrayOf(
                    InetAddress.getByName("192.168.1.50"),
                    InetAddress.getByName("8.8.8.8"),
                )
            },
        )
        assertFtpError(FtpErrorCode.NON_LOCAL_HOST) {
            mixedResolverClient.uploadFiles(
                config = FtpTargetConfig(host = "dual-record.local", port = 21),
                files = emptyList(),
            )
        }

        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("192.168.1.25")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("10.0.0.2")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("172.16.0.10")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("169.254.1.1")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("::1")))
        assertTrue(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("fd12:3456:789a::1")))
        assertFalse(ConsoleFtpClient.isLocalNetworkAddress(InetAddress.getByName("8.8.8.8")))
    }

    @Test
    fun rejectsPasvHostMismatchToPreventFtpBounce() = runBlocking {
        FakeLoopbackFtpServer(
            supportEpsv = false,
            existingDirs = mutableSetOf("/dev_hdd0", "/dev_hdd0/PS3ISO"),
            overridePasvHost = "192,168,1,99",
        ).use { server ->
            val client = ConsoleFtpClient()
            assertFtpError(FtpErrorCode.PASV_HOST_MISMATCH) {
                client.uploadFiles(
                    config = FtpTargetConfig(
                        host = "127.0.0.1",
                        port = server.port,
                        remoteDir = ConsoleIsoFtpFolder.PS3ISO.remotePath,
                    ),
                    files = listOf(
                        FtpUploadItem("bounce.iso", 8L) { ByteArrayInputStream(ByteArray(8)) },
                    ),
                )
            }
        }
    }

    @Test
    fun cancellationClosesSocketsPromptlyDuringBlockedIo() = runBlocking {
        val storReached = CountDownLatch(1)
        val serverSawDisconnect = CountDownLatch(1)
        FakeLoopbackFtpServer(
            supportEpsv = false,
            existingDirs = mutableSetOf("/dev_hdd0", "/dev_hdd0/PS3ISO"),
            stallOnStor = true,
            onStorReached = { storReached.countDown() },
            onClientDisconnected = { serverSawDisconnect.countDown() },
        ).use { server ->
            val client = ConsoleFtpClient()
            var cancelled = false
            val job = launch(Dispatchers.IO) {
                try {
                    client.uploadFiles(
                        config = FtpTargetConfig(
                            host = "127.0.0.1",
                            port = server.port,
                            remoteDir = ConsoleIsoFtpFolder.PS3ISO.remotePath,
                            readTimeoutMs = 15_000,
                        ),
                        files = listOf(
                            FtpUploadItem("stalled.iso", 4L) { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) },
                        ),
                    )
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }

            assertTrue("Server did not reach STOR in time", storReached.await(3, TimeUnit.SECONDS))
            job.cancel()
            withTimeout(2_000L) {
                job.join()
            }
            assertTrue("Upload coroutine should finish with CancellationException", cancelled)
            assertTrue(
                "Control socket should close promptly after cancellation",
                serverSawDisconnect.await(2, TimeUnit.SECONDS),
            )
        }
    }

    @Test fun preservesExistingTargetAndCleansOnlyPartialUpload() = runBlocking {
        for (existing in listOf(true, false)) {
            FakeLoopbackFtpServer().use { server ->
                val target = "/dev_hdd0/game.iso"
                val original = byteArrayOf(7)
                if (existing) server.storedFiles[target] = original
                val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = "/dev_hdd0")
                assertFtpError(FtpErrorCode.TRANSFER_FAILED) {
                    ConsoleFtpClient().uploadFiles(config, listOf(FtpUploadItem("game.iso", 10L) {
                        byteArrayOf(1).inputStream()
                    }))
                }
                assertTrue(server.commands.none { it.startsWith("RNTO ") || it == "DELE game.iso" })
                if (existing) {
                    assertArrayEquals(original, server.storedFiles[target])
                    assertTrue(server.commands.none { it.startsWith("STOR ") || it.startsWith("DELE ") })
                } else {
                    val tempName = server.commands.single { it.startsWith("STOR ") }.removePrefix("STOR ")
                    assertTrue(server.commands.contains("DELE $tempName"))
                    assertTrue(server.storedFiles.isEmpty())
                }
            }
        }
    }

    @Test fun overwriteExistingUsesBackupRenameAndDeletesBackupOnSuccess() = runBlocking {
        FakeLoopbackFtpServer(refuseRntoOverExisting = true).use { server ->
            val target = "/dev_hdd0/game.iso"
            server.storedFiles[target] = byteArrayOf(7, 7)
            val replacement = byteArrayOf(1, 2, 3, 4)
            val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = "/dev_hdd0", overwriteExisting = true)
            ConsoleFtpClient().uploadFiles(config, listOf(FtpUploadItem("game.iso", replacement.size.toLong()) {
                replacement.inputStream()
            }))
            assertArrayEquals(replacement, server.storedFiles[target])
            assertTrue(server.commands.none { it == "DELE game.iso" })
            val backupCmd = server.commands.single { it.startsWith("RNTO .cdk_bak_") }
            val backupName = backupCmd.removePrefix("RNTO ")
            assertTrue(server.commands.contains("DELE $backupName"))
            assertEquals(setOf(target), server.storedFiles.keys)
        }
    }

    @Test fun overwriteExistingRestoresOriginalWhenSecondRenameFails() = runBlocking {
        FakeLoopbackFtpServer(refuseRntoOverExisting = true, failTmpRntoAfterBackup = true).use { server ->
            val target = "/dev_hdd0/game.iso"
            val original = byteArrayOf(7, 7)
            server.storedFiles[target] = original
            val replacement = byteArrayOf(1, 2, 3, 4)
            val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = "/dev_hdd0", overwriteExisting = true)
            assertFtpError(FtpErrorCode.TRANSFER_FAILED) {
                ConsoleFtpClient().uploadFiles(config, listOf(FtpUploadItem("game.iso", replacement.size.toLong()) {
                    replacement.inputStream()
                }))
            }
            assertArrayEquals(original, server.storedFiles[target])
            assertEquals(setOf(target), server.storedFiles.keys)
            val tempName = server.commands.single { it.startsWith("STOR .cdk_tmp_") }.removePrefix("STOR ")
            assertTrue(server.commands.contains("DELE $tempName"))
            assertTrue(server.commands.none { it == "DELE game.iso" })
        }
    }

    @Test
    fun blockingPasvAcceptWithEpsv202FallbackWorksForMlsdAndRetrWithMaxBytes() = runBlocking {
        val dirs = mutableSetOf(
            "/dev_hdd0",
            "/dev_hdd0/home",
            "/dev_hdd0/home/00000001",
            "/dev_hdd0/home/00000001/savedata",
            "/dev_hdd0/home/00000001/savedata/BLES00001-SAVE",
        )
        FakeLoopbackFtpServer(
            supportEpsv = false,
            epsvReplyCode = 202,
            blockAcceptInPasv = true,
            existingDirs = dirs,
        ).use { server ->
            val sfoBytes = ByteArray(1_024) { ((it * 19 + 5) and 0xFF).toByte() }
            val dataBytes = ByteArray(90_000) { ((it * 7) and 0xFF).toByte() }
            server.storedFiles["/dev_hdd0/home/00000001/savedata/BLES00001-SAVE/PARAM.SFO"] = sfoBytes
            server.storedFiles["/dev_hdd0/home/00000001/savedata/BLES00001-SAVE/USR-DATA"] = dataBytes

            val client = ConsoleFtpClient()
            val config = FtpTargetConfig(host = "127.0.0.1", port = server.port)
            val listed = client.listDirectory(config, "/dev_hdd0/home/00000001/savedata/BLES00001-SAVE")

            assertEquals(setOf("PARAM.SFO", "USR-DATA"), listed.map { it.name }.toSet())
            val sfoEntry = listed.first { it.name == "PARAM.SFO" }
            assertFalse(sfoEntry.isDirectory)
            assertEquals(sfoBytes.size.toLong(), sfoEntry.sizeBytes)
            assertEquals(1797689880L, sfoEntry.modifiedEpochSec)
            assertTrue(server.commands.contains("EPSV"))
            assertTrue(server.commands.contains("PASV"))
            assertTrue(server.commands.contains("MLSD"))

            // Baixa via RETR validando progresso e integridade binária sob accept() bloqueante no PASV.
            val out = ByteArrayOutputStream()
            val retrProgress = mutableListOf<FtpProgress>()
            val downloadedCount = client.downloadFile(
                config = config,
                remotePath = "/dev_hdd0/home/00000001/savedata/BLES00001-SAVE/USR-DATA",
                outputStream = out,
                maxBytes = 100_000L,
                onProgress = { retrProgress += it },
            )
            assertEquals(dataBytes.size.toLong(), downloadedCount)
            assertArrayEquals(dataBytes, out.toByteArray())
            assertTrue(retrProgress.isNotEmpty())
            assertEquals(dataBytes.size.toLong(), retrProgress.last().bytesSent)

            // Confirma que o servidor aceitou o socket TCP de dados DENTRO do handler PASV antes de MLSD/RETR.
            assertTrue(server.pasvBlockingAcceptCount.get() >= 2)

            // Rejeita arquivo maior que maxBytes com TOO_LARGE.
            assertFtpError(FtpErrorCode.TOO_LARGE) {
                client.downloadBytes(
                    config = config,
                    remotePath = "/dev_hdd0/home/00000001/savedata/BLES00001-SAVE/USR-DATA",
                    maxBytes = 1_024L,
                )
            }
        }
    }

    @Test
    fun listDirectoryFallsBackCleanlyToListWhenMlsdReturns502() = runBlocking {
        val dirs = mutableSetOf(
            "/dev_hdd0",
            "/dev_hdd0/savedata",
            "/dev_hdd0/savedata/vmc",
            "/dev_hdd0/savedata/vmc/SUBDIR",
        )
        FakeLoopbackFtpServer(
            supportEpsv = false,
            epsvReplyCode = 202,
            blockAcceptInPasv = true,
            supportMlsd = false,
            existingDirs = dirs,
        ).use { server ->
            server.storedFiles["/dev_hdd0/savedata/vmc/CARD1.VM1"] = ByteArray(131_072) { 0x11.toByte() }
            val client = ConsoleFtpClient()
            val config = FtpTargetConfig(host = "127.0.0.1", port = server.port)

            val entries = client.listRemoteVmcs(config)
            assertEquals(listOf("CARD1.VM1", "SUBDIR"), entries.map { it.name })
            assertFalse(entries.first { it.name == "CARD1.VM1" }.isDirectory)
            assertEquals(131_072L, entries.first { it.name == "CARD1.VM1" }.sizeBytes)
            assertTrue(entries.first { it.name == "SUBDIR" }.isDirectory)
            assertTrue(server.commands.contains("MLSD"))
            assertTrue(server.commands.contains("LIST"))
        }
    }

    @Test
    fun allowlistStrictlyBlocksDevBlindDevFlashAndRequiresOptInForXRegistryReadOnly() = runBlocking {
        val dirs = mutableSetOf(
            "/dev_hdd0",
            "/dev_flash2",
            "/dev_flash2/etc",
        )
        FakeLoopbackFtpServer(
            blockAcceptInPasv = true,
            existingDirs = dirs,
        ).use { server ->
            val xRegPayload = "XREG_FAKE_HEADER".encodeToByteArray()
            server.storedFiles[ConsoleFtpClient.XREGISTRY_REMOTE_PATH] = xRegPayload

            val client = ConsoleFtpClient()
            val config = FtpTargetConfig(host = "127.0.0.1", port = server.port)

            val forbiddenPaths = listOf(
                "/dev_blind",
                "/dev_blind/vsh/module/sys.sprx",
                "/dev_flash/vsh/etc/version.txt",
                "/dev_flash2/etc/other.sys",
                "/dev_flash3/data",
                "/dev_rewrite/vsh",
                "/dev_usb000/SAVEDATA",
                "/dev_hdd0/vsh/task.dat",
                "/dev_hdd0/game/TEST00001",
                "/dev_hdd0/home/not8digits/savedata",
            )
            for (forbidden in forbiddenPaths) {
                assertFtpError(FtpErrorCode.ACCESS_DENIED_PATH) {
                    client.listDirectory(config, forbidden)
                }
                assertFtpError(FtpErrorCode.ACCESS_DENIED_PATH) {
                    client.downloadBytes(config.copy(allowXRegistryRead = true), forbidden)
                }
            }

            // Sem opt-in explícito, até xRegistry.sys é bloqueado.
            assertFtpError(FtpErrorCode.ACCESS_DENIED_PATH) {
                client.downloadBytes(config, ConsoleFtpClient.XREGISTRY_REMOTE_PATH)
            }

            // Com opt-in explícito de leitura, xRegistry.sys é lido; mas escrita permanece bloqueada.
            assertArrayEquals(xRegPayload, client.downloadXRegistrySys(config))
            assertFtpError(FtpErrorCode.ACCESS_DENIED_PATH) {
                client.uploadFiles(
                    config = config.copy(remoteDir = "/dev_flash2/etc", allowXRegistryRead = true),
                    files = listOf(FtpUploadItem("xRegistry.sys", 4L) { ByteArrayInputStream(ByteArray(4)) }),
                )
            }

            // restoreDirectoryStaged nunca aceita mover a raiz do usuário ou a pasta inteira savedata.
            assertFtpError(FtpErrorCode.ACCESS_DENIED_PATH) {
                client.restoreDirectoryStaged(
                    config = config,
                    remoteTargetDir = "/dev_hdd0/home/00000001/savedata",
                    files = listOf(FtpRestoreItem("PARAM.SFO", 4L) { ByteArrayInputStream(ByteArray(4)) }),
                )
            }
        }
    }

    @Test
    fun listConsoleUsersAndListRemoteSavesReadUsernamesAndAllSaveCategories() = runBlocking {
        val portableFolder = RemoteSaveCategory.PORTABLE.folderName
        val classic2Folder = RemoteSaveCategory.CLASSIC_2.folderName
        val dirs = mutableSetOf(
            "/dev_hdd0",
            "/dev_hdd0/home",
            "/dev_hdd0/home/00000001",
            "/dev_hdd0/home/00000001/savedata",
            "/dev_hdd0/home/00000001/savedata/BCES00100-AUTO",
            "/dev_hdd0/home/00000001/$portableFolder",
            "/dev_hdd0/home/00000001/$portableFolder/ULUS10001DATA00",
            "/dev_hdd0/home/00000001/minis_savedata",
            "/dev_hdd0/home/00000001/minis_savedata/NPUZ00010SAVE",
            "/dev_hdd0/home/00000001/$classic2Folder",
            "/dev_hdd0/home/00000001/$classic2Folder/SLUS20001",
            "/dev_hdd0/home/00000002",
            "/dev_hdd0/home/temp_ignored",
        )
        FakeLoopbackFtpServer(
            epsvReplyCode = 202,
            blockAcceptInPasv = true,
            existingDirs = dirs,
        ).use { server ->
            server.storedFiles["/dev_hdd0/home/00000001/localusername"] = " Jogador Principal\u0000\n".encodeToByteArray()

            val client = ConsoleFtpClient()
            val config = FtpTargetConfig(host = "127.0.0.1", port = server.port)

            val users = client.listConsoleUsers(config)
            assertEquals(2, users.size)
            assertEquals("00000001", users[0].userId8)
            assertEquals("Jogador Principal", users[0].localUsername)
            assertEquals("00000002", users[1].userId8)
            assertEquals("00000002", users[1].localUsername)

            val saves = client.listRemoteSaves(config, "00000001")
            assertEquals(4, saves.size)
            assertEquals(
                listOf(
                    RemoteSaveCategory.CONSOLE to "BCES00100-AUTO",
                    RemoteSaveCategory.PORTABLE to "ULUS10001DATA00",
                    RemoteSaveCategory.PORTABLE_MINIS to "NPUZ00010SAVE",
                    RemoteSaveCategory.CLASSIC_2 to "SLUS20001",
                ),
                saves.map { it.category to it.folderName },
            )
        }
    }

    @Test
    fun restoreDirectoryStagedAvoidsWebmanUnlockSavedataCorruptionVerifiesSizeAndCleansBackup() = runBlocking {
        val targetDir = "/dev_hdd0/home/00000001/savedata/BLES00500-SLOT1"
        val dirs = mutableSetOf(
            "/dev_hdd0",
            "/dev_hdd0/tmp",
            "/dev_hdd0/home",
            "/dev_hdd0/home/00000001",
            "/dev_hdd0/home/00000001/savedata",
            targetDir,
            "$targetDir/NESTED",
        )
        FakeLoopbackFtpServer(
            epsvReplyCode = 202,
            blockAcceptInPasv = true,
            simulateWebmanUnlockSavedata = true,
            existingDirs = dirs,
        ).use { server ->
            // Pré-popula arquivos antigos no destino (que serão movidos para cdk_bak_ e depois limpos via DELE + RMD).
            server.storedFiles["$targetDir/PARAM.SFO"] = "OLD_SFO".encodeToByteArray()
            server.storedFiles["$targetDir/OLD_ONLY.BIN"] = byteArrayOf(9, 9, 9)
            server.storedFiles["$targetDir/NESTED/LEGACY.DAT"] = byteArrayOf(8, 8)

            val signedSfo = ByteArray(512) { idx -> (0xA5 xor (idx and 0xFF)).toByte() }
            val signedPfd = ByteArray(32_768) { idx -> ((idx * 13 + 3) and 0xFF).toByte() }
            val nestedPayload = "SUB_SAVE_PAYLOAD".encodeToByteArray()

            // Confirma que tanto uploadFiles (via .cdk_tmp_ + RNFR/RNTO) quanto restoreDirectoryStaged evitam STOR direto em PARAM.SFO.
            val directControlClient = ConsoleFtpClient()
            val config = FtpTargetConfig(host = "127.0.0.1", port = server.port)
            directControlClient.uploadFiles(
                config = config.copy(remoteDir = "$targetDir/NESTED", overwriteExisting = true),
                files = listOf(FtpUploadItem("PARAM.SFO", signedSfo.size.toLong()) { ByteArrayInputStream(signedSfo) }),
            )
            assertArrayEquals(
                "uploadFiles com nome temporário também deve evitar a mutação STOR direta de unlock_savedata",
                signedSfo,
                server.storedFiles["$targetDir/NESTED/PARAM.SFO"],
            )

            // Agora executa restoreDirectoryStaged via /dev_hdd0/tmp/cdk_stg_<id> -> RNFR/RNTO.
            val phases = mutableListOf<FtpRestorePhase>()
            val result = directControlClient.restoreDirectoryStaged(
                config = config,
                remoteTargetDir = targetDir,
                stagingId = "stg_ok_0001",
                files = listOf(
                    FtpRestoreItem(
                        relativePath = "PARAM.SFO",
                        sizeBytes = signedSfo.size.toLong(),
                        modifiedEpochSec = 1_766_164_680L,
                        openInputStream = { ByteArrayInputStream(signedSfo) },
                    ),
                    FtpRestoreItem(
                        relativePath = "PARAM.PFD",
                        sizeBytes = signedPfd.size.toLong(),
                        modifiedEpochSec = 1_766_164_680L,
                        openInputStream = { ByteArrayInputStream(signedPfd) },
                    ),
                    FtpRestoreItem(
                        relativePath = "SUB/DATA.BIN",
                        sizeBytes = nestedPayload.size.toLong(),
                        modifiedEpochSec = 1_766_164_680L,
                        openInputStream = { ByteArrayInputStream(nestedPayload) },
                    ),
                ),
                onPhaseChanged = { phases += it },
            )

            assertTrue(result.hadExistingTarget)
            assertTrue(result.backupCleanedUp)
            assertEquals(3, result.mfmtAppliedCount)
            assertEquals(FtpRestorePhase.COMPLETED, result.phaseReached)
            assertTrue(phases.contains(FtpRestorePhase.STAGING_VERIFIED))
            assertTrue(phases.contains(FtpRestorePhase.TARGET_MOVED_TO_BACKUP))
            assertTrue(phases.contains(FtpRestorePhase.STAGING_PROMOTED))
            assertTrue(phases.contains(FtpRestorePhase.CLEANED_UP))

            // PARAM.SFO permanece 100% íntegro (hash PFD preservado) porque o STOR ocorreu em /dev_hdd0/tmp/cdk_stg_*.
            assertArrayEquals(signedSfo, server.storedFiles["$targetDir/PARAM.SFO"])
            assertArrayEquals(signedPfd, server.storedFiles["$targetDir/PARAM.PFD"])
            assertArrayEquals(nestedPayload, server.storedFiles["$targetDir/SUB/DATA.BIN"])
            assertFalse(server.storedFiles.containsKey("$targetDir/OLD_ONLY.BIN"))
            assertFalse(server.storedFiles.containsKey("$targetDir/NESTED/LEGACY.DAT"))

            // Nenhum resíduo de staging ou backup em /dev_hdd0/tmp.
            assertTrue(server.storedFiles.keys.none { it.startsWith("/dev_hdd0/tmp/cdk_") })
            assertTrue(server.existingDirs.none { it.startsWith("/dev_hdd0/tmp/cdk_") })
        }
    }

    @Test fun lostBackupReplyRestoresDirectoryOnFreshSession() = runBlocking {
        val dir = "/dev_hdd0/home/00000001/savedata/SLOT"
        FakeLoopbackFtpServer(dropBackupReply = true).use { server ->
            server.existingDirs += dir
            server.storedFiles["$dir/data"] = byteArrayOf(9)
            val config = FtpTargetConfig("127.0.0.1", port = server.port)
            val failure = runCatching {
                ConsoleFtpClient().restoreDirectoryStaged(config, dir,
                    listOf(FtpRestoreItem("data", 1L) { byteArrayOf(1).inputStream() }))
            }.exceptionOrNull() as ConsoleFtpException
            assertEquals(FtpRestorePhase.ROLLED_BACK, failure.phaseReached)
            assertTrue(server.commands.count { it.startsWith("USER ") } >= 2)
            assertArrayEquals(byteArrayOf(9), server.storedFiles["$dir/data"])
            assertTrue(server.existingDirs.none { it.startsWith("/dev_hdd0/tmp/cdk_") })
        }
    }

    @Test fun cancelledAfterBackupRestoresFile() = checkInterruptedOverwrite(cancel = true)

    @Test fun lostBackupReplyRestoresFile() = checkInterruptedOverwrite(cancel = false)

    private fun checkInterruptedOverwrite(cancel: Boolean) = runBlocking {
        val moved = CountDownLatch(1)
        FakeLoopbackFtpServer(
            refuseRntoOverExisting = true, dropBackupReply = !cancel,
            pauseAfterBackup = if (cancel) moved else null,
        ).use { server ->
            val target = "/dev_hdd0/game.iso"
            server.storedFiles[target] = byteArrayOf(7)
            val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = "/dev_hdd0", overwriteExisting = true)
            var failure: Throwable? = null
            val job = launch(Dispatchers.IO) {
                failure = runCatching {
                    ConsoleFtpClient().uploadFiles(config, listOf(FtpUploadItem("game.iso", 1L) {
                        byteArrayOf(1).inputStream()
                    }))
                }.exceptionOrNull()
            }
            if (cancel) {
                assertTrue(moved.await(5, TimeUnit.SECONDS))
                job.cancel()
            }
            withTimeout(5000) { job.join() }
            if (cancel) assertTrue(failure is CancellationException)
            else assertEquals(FtpErrorCode.PROTOCOL_ERROR, (failure as ConsoleFtpException).code)
            assertTrue(server.commands.count { it.startsWith("USER ") } >= 2)
            assertArrayEquals(byteArrayOf(7), server.storedFiles[target])
            assertEquals(setOf(target), server.storedFiles.keys)
        }
    }

    @Test fun ambiguous550RequiresParentListingAndBlocksUnsafeUploads() = runBlocking {
        val dir = "/dev_hdd0/home/00000001"
        val client = ConsoleFtpClient()
        val cases = listOf(
            Triple("550 Permission denied", false, RemoteTargetExistence.UNKNOWN),
            Triple("550 File Error", true, RemoteTargetExistence.UNKNOWN),
            Triple("550 File Error \"$dir/data\"", false, RemoteTargetExistence.NOT_FOUND),
        )
        for ((message, present, expected) in cases) {
            val absent = expected == RemoteTargetExistence.NOT_FOUND
            FakeLoopbackFtpServer(probeError = message, supportMlsd = !present).use { server ->
                server.existingDirs += dir
                if (present) {
                    server.existingDirs += "$dir/child"
                    server.storedFiles["$dir/data"] = byteArrayOf(7)
                }
                val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = dir)
                assertEquals(expected, client.probeRemoteDirectoryExistence(config, "$dir/child"))
                assertEquals(expected, client.probeRemoteFileExistence(config, dir, "data"))
                if (!absent) {
                    for (overwrite in listOf(false, true)) {
                        assertFtpError(if (overwrite) FtpErrorCode.PROTOCOL_ERROR else FtpErrorCode.TRANSFER_FAILED) {
                            client.uploadFiles(config.copy(overwriteExisting = overwrite),
                                listOf(FtpUploadItem("data", 1L) { byteArrayOf(1).inputStream() }))
                        }
                    }
                    assertTrue(server.commands.none { it.startsWith("STOR ") || it.startsWith("RNFR ") })
                }
                assertEquals(present || absent, "MLSD" in server.commands)
            }
        }
    }

    @Test fun partialOrUnrecognizedListCannotConfirmAbsenceOn550() = runBlocking {
        val dir = "/dev_hdd0/home/00000001"
        val client = ConsoleFtpClient()
        FakeLoopbackFtpServer(
            probeError = "550 File Error \"$dir/data\"",
            supportMlsd = true,
            customMlsdLines = listOf("error=550 data unavailable"),
        ).use { server ->
            server.existingDirs += dir
            val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = dir)
            assertEquals(RemoteTargetExistence.UNKNOWN, client.probeRemoteFileExistence(config, dir, "data"))
            assertFtpError(FtpErrorCode.TRANSFER_FAILED) {
                client.uploadFiles(
                    config.copy(overwriteExisting = false),
                    listOf(FtpUploadItem("data", 1L) { byteArrayOf(1).inputStream() }),
                )
            }
            assertTrue(server.commands.none { it.startsWith("STOR ") || it.startsWith("RNFR ") })
        }
        FakeLoopbackFtpServer(
            probeError = "550 File Error \"$dir/data\"",
            supportMlsd = false,
            customListLines = listOf(
                "total 4",
                "drwxrwxrwx 1 root  root              0 Dec 19 14:18 .",
                "drwxrwxrwx 1 root  root              0 Dec 19 14:18 ..",
                "UNRECOGNIZED_FORMAT_ENTRY data 2026-12-19",
            ),
        ).use { server ->
            server.existingDirs += dir
            val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = dir)
            assertEquals(RemoteTargetExistence.UNKNOWN, client.probeRemoteFileExistence(config, dir, "data"))
            assertEquals(RemoteTargetExistence.UNKNOWN, client.probeRemoteDirectoryExistence(config, "$dir/child"))
            assertFtpError(FtpErrorCode.TRANSFER_FAILED) {
                client.uploadFiles(
                    config.copy(overwriteExisting = false),
                    listOf(FtpUploadItem("data", 1L) { byteArrayOf(1).inputStream() }),
                )
            }
            assertTrue(server.commands.none { it.startsWith("STOR ") || it.startsWith("RNFR ") })
        }
        FakeLoopbackFtpServer(
            probeError = "550 File Error \"$dir/data\"",
            supportMlsd = false,
            customListLines = listOf(
                "total 4",
                "drwxrwxrwx 1 root  root              0 Dec 19 14:18 .",
                "drwxrwxrwx 1 root  root              0 Dec 19 14:18 ..",
                "-rw-rw-rw- 1 root  root              7 Dec 19 14:18 OTHER.BIN",
            ),
        ).use { server ->
            server.existingDirs += dir
            val config = FtpTargetConfig("127.0.0.1", port = server.port, remoteDir = dir)
            assertEquals(RemoteTargetExistence.NOT_FOUND, client.probeRemoteFileExistence(config, dir, "data"))
        }
    }

    @Test fun probesDistinguishMissingFromProtocolFailure() = runBlocking {
        val client = ConsoleFtpClient()
        val dir = "/dev_hdd0/home/00000001"
        FakeLoopbackFtpServer().use { server ->
            val config = FtpTargetConfig(host = "127.0.0.1", port = server.port)
            server.existingDirs += dir
            server.storedFiles["$dir/data"] = byteArrayOf(1)
            assertEquals(RemoteTargetExistence.EXISTS, client.probeRemoteDirectoryExistence(config, dir))
            assertEquals(RemoteTargetExistence.NOT_FOUND, client.probeRemoteDirectoryExistence(config, "$dir/absent"))
            assertEquals(RemoteTargetExistence.EXISTS, client.probeRemoteFileExistence(config, dir, "data"))
            assertEquals(RemoteTargetExistence.NOT_FOUND, client.probeRemoteFileExistence(config, dir, "absent"))
            server.rejectProbes = true
            assertEquals(RemoteTargetExistence.UNKNOWN, client.probeRemoteDirectoryExistence(config, dir))
            assertEquals(RemoteTargetExistence.UNKNOWN, client.probeRemoteFileExistence(config, dir, "data"))
        }
    }

    @Test fun lostControlConnectionDuringPromotionRestoresBackup() = runBlocking {
        val dir = "/dev_hdd0/home/00000001/savedata/SLOT"
        for (stall in listOf(false, true)) {
            FakeLoopbackFtpServer(disconnectOnPromotion = !stall, stallOnPromotion = stall).use { server ->
                server.existingDirs += dir
                server.storedFiles["$dir/data"] = byteArrayOf(9)
                val config = FtpTargetConfig(host = "127.0.0.1", port = server.port, readTimeoutMs = 1000)
                val failure = runCatching {
                    ConsoleFtpClient().restoreDirectoryStaged(config, dir,
                        listOf(FtpRestoreItem("data", 1L) { ByteArrayInputStream(byteArrayOf(1)) }))
                }.exceptionOrNull() as ConsoleFtpException
                assertEquals(FtpRestorePhase.ROLLED_BACK, failure.phaseReached)
                assertEquals(if (stall) FtpErrorCode.TIMEOUT else FtpErrorCode.PROTOCOL_ERROR, failure.code)
                assertArrayEquals(byteArrayOf(9), server.storedFiles["$dir/data"])
                assertTrue(server.commands.count { it.startsWith("USER ") } >= 2)
            }
        }
    }

    @Test fun reconnectsAfterMidSwapIoAndTimeout() = runBlocking {
        val dir = "/dev_hdd0/home/00000001/savedata/SLOT"
        for (failure in listOf(java.io.IOException(), java.net.SocketTimeoutException(), CancellationException())) {
            FakeLoopbackFtpServer().use { server ->
                val config = FtpTargetConfig(host = "127.0.0.1", port = server.port)
                server.existingDirs += dir
                server.storedFiles["$dir/data"] = byteArrayOf(9)
                val phases = mutableListOf<FtpRestorePhase>()
                val result = runCatching {
                    ConsoleFtpClient().restoreDirectoryStaged(config, dir,
                        listOf(FtpRestoreItem("data", 1L) { ByteArrayInputStream(byteArrayOf(1)) }),
                        onBeforeSwap = { _, _ -> assertEquals(FtpRestorePhase.STAGING_VERIFIED, phases.last()) },
                        onPhaseChanged = {
                            phases += it
                            if (it == FtpRestorePhase.TARGET_MOVED_TO_BACKUP) throw failure
                        })
                }.exceptionOrNull()
                if (failure is CancellationException) assertTrue(result is CancellationException)
                else assertEquals(if (failure is java.net.SocketTimeoutException) FtpErrorCode.TIMEOUT
                    else FtpErrorCode.TRANSFER_FAILED, (result as ConsoleFtpException).code)
                assertEquals(FtpRestorePhase.ROLLED_BACK, phases.last())
                assertTrue(server.commands.count { it.startsWith("USER ") } >= 2)
                assertArrayEquals(byteArrayOf(9), server.storedFiles["$dir/data"])
            }
        }
    }

    @Test
    fun restoreDirectoryStagedRollsBackImmediatelyWhenSecondRntoFailsAndPreservesOriginalSave() = runBlocking {
        val targetDir = "/dev_hdd0/home/00000001/savedata/BLES00999-MAIN"
        val dirs = mutableSetOf(
            "/dev_hdd0",
            "/dev_hdd0/tmp",
            "/dev_hdd0/home",
            "/dev_hdd0/home/00000001",
            "/dev_hdd0/home/00000001/savedata",
            targetDir,
        )
        FakeLoopbackFtpServer(
            epsvReplyCode = 202,
            blockAcceptInPasv = true,
            failPromoteStagingToTarget = true,
            existingDirs = dirs,
        ).use { server ->
            val originalSfo = "ORIGINAL_SFO_BYTES".encodeToByteArray()
            val originalData = "ORIGINAL_USER_SAVE".encodeToByteArray()
            server.storedFiles["$targetDir/PARAM.SFO"] = originalSfo
            server.storedFiles["$targetDir/SAVE.DAT"] = originalData

            val client = ConsoleFtpClient()
            val config = FtpTargetConfig(host = "127.0.0.1", port = server.port)
            val phases = mutableListOf<FtpRestorePhase>()

            try {
                client.restoreDirectoryStaged(
                    config = config,
                    remoteTargetDir = targetDir,
                    stagingId = "stg_rb_0002",
                    files = listOf(
                        FtpRestoreItem("PARAM.SFO", 8L) { ByteArrayInputStream(ByteArray(8) { 1.toByte() }) },
                        FtpRestoreItem("SAVE.DAT", 16L) { ByteArrayInputStream(ByteArray(16) { 2.toByte() }) },
                    ),
                    onPhaseChanged = { phases += it },
                )
                fail("Esperava ConsoleFtpException após falha simulada na promoção do staging")
            } catch (e: ConsoleFtpException) {
                assertEquals(FtpErrorCode.TRANSFER_FAILED, e.code)
                assertEquals(FtpRestorePhase.ROLLED_BACK, e.phaseReached)
            }

            assertTrue(phases.contains(FtpRestorePhase.TARGET_MOVED_TO_BACKUP))
            assertTrue(phases.contains(FtpRestorePhase.ROLLED_BACK))

            // O save original do usuário foi integralmente restaurado e o staging foi removido com DELE + RMD.
            assertArrayEquals(originalSfo, server.storedFiles["$targetDir/PARAM.SFO"])
            assertArrayEquals(originalData, server.storedFiles["$targetDir/SAVE.DAT"])
            assertTrue(server.storedFiles.keys.none { it.startsWith("/dev_hdd0/tmp/cdk_stg_") })
            assertTrue(server.existingDirs.none { it.startsWith("/dev_hdd0/tmp/cdk_stg_") })
        }
    }

    @Test
    fun restoreDirectoryStagedAbortsBeforeSwapWhenSizeVerificationDetectsMismatch() = runBlocking {
        val targetDir = "/dev_hdd0/home/00000001/savedata/BLES00777-SLOT"
        val dirs = mutableSetOf(
            "/dev_hdd0",
            "/dev_hdd0/tmp",
            "/dev_hdd0/home",
            "/dev_hdd0/home/00000001",
            "/dev_hdd0/home/00000001/savedata",
            targetDir,
        )
        FakeLoopbackFtpServer(
            blockAcceptInPasv = true,
            corruptReportedSizeForFile = "PARAM.PFD",
            existingDirs = dirs,
        ).use { server ->
            val untouched = "KEEP_SAFE".encodeToByteArray()
            server.storedFiles["$targetDir/PARAM.SFO"] = untouched

            val client = ConsoleFtpClient()
            val config = FtpTargetConfig(host = "127.0.0.1", port = server.port)

            assertFtpError(FtpErrorCode.SIZE_MISMATCH) {
                client.restoreDirectoryStaged(
                    config = config,
                    remoteTargetDir = targetDir,
                    stagingId = "stg_sz_0003",
                    files = listOf(
                        FtpRestoreItem("PARAM.SFO", 12L) { ByteArrayInputStream(ByteArray(12)) },
                        FtpRestoreItem("PARAM.PFD", 32L) { ByteArrayInputStream(ByteArray(32)) },
                    ),
                )
            }

            assertArrayEquals(untouched, server.storedFiles["$targetDir/PARAM.SFO"])
            assertTrue(server.commands.none { it.startsWith("RNFR ") })
            assertTrue(server.storedFiles.keys.none { it.startsWith("/dev_hdd0/tmp/cdk_stg_") })
            assertTrue(server.existingDirs.none { it.startsWith("/dev_hdd0/tmp/cdk_stg_") })
        }
    }

    private suspend fun assertFtpError(expected: FtpErrorCode, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected ConsoleFtpException($expected)")
        } catch (e: ConsoleFtpException) {
            assertEquals(expected, e.code)
        }
    }

    private class FakeLoopbackFtpServer(
        private val supportEpsv: Boolean = false,
        private val epsvReplyCode: Int = 502,
        private val blockAcceptInPasv: Boolean = false,
        private val supportMlsd: Boolean = true,
        private val simulateWebmanUnlockSavedata: Boolean = false,
        private val failPromoteStagingToTarget: Boolean = false,
        private val dropBackupReply: Boolean = false,
        private val pauseAfterBackup: CountDownLatch? = null,
        private val probeError: String? = null,
        private val disconnectOnPromotion: Boolean = false,
        private val stallOnPromotion: Boolean = false,
        private val corruptReportedSizeForFile: String? = null,
        val existingDirs: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { add("/dev_hdd0") },
        private val mkdAlwaysReturns550AndCreatesDir: Boolean = false,
        private val overridePasvHost: String? = null,
        private val stallOnStor: Boolean = false,
        private val onStorReached: (() -> Unit)? = null,
        private val onClientDisconnected: (() -> Unit)? = null,
        private val refuseRntoOverExisting: Boolean = false,
        private val failTmpRntoAfterBackup: Boolean = false,
        private val customMlsdLines: List<String>? = null,
        private val customListLines: List<String>? = null,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        private val activeSockets = CopyOnWriteArrayList<Closeable>()

        @Volatile var rejectProbes = false
        val port: Int get() = serverSocket.localPort
        val commands = CopyOnWriteArrayList<String>()
        val storedFiles = ConcurrentHashMap<String, ByteArray>()
        val modifiedTimestamps = ConcurrentHashMap<String, String>()
        val pasvBlockingAcceptCount = AtomicInteger(0)

        private val thread = Thread({
            while (!closed.get()) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                activeSockets += client
                handleClient(client)
            }
        }, "fake-ftp-server").apply {
            isDaemon = true
            start()
        }

        private fun handleClient(socket: Socket) {
            var renameFrom = ""
            var currentDir = "/"
            var dataServer: ServerSocket? = null
            var acceptedDataSocket: Socket? = null

            fun closePassiveResources() {
                runCatching { acceptedDataSocket?.close() }
                acceptedDataSocket = null
                runCatching { dataServer?.close() }
                dataServer = null
            }

            fun acquireDataConnection(): Socket? {
                acceptedDataSocket?.let { preAccepted ->
                    acceptedDataSocket = null
                    return preAccepted
                }
                val ds = dataServer ?: return null
                ds.soTimeout = 5_000
                return ds.accept().also { activeSockets += it }
            }

            try {
                socket.soTimeout = 5_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

                fun send(line: String) {
                    writer.write(line)
                    writer.write("\r\n")
                    writer.flush()
                }

                send("220-Fake Loopback FTP")
                send("220 Ready")

                while (!closed.get()) {
                    val line = reader.readLine() ?: break
                    commands += line
                    val verb = line.substringBefore(' ').uppercase()
                    val arg = if (' ' in line) line.substringAfter(' ') else ""
                    if (probeError != null && ((verb == "CWD" && arg.endsWith("/child")) ||
                            (verb == "SIZE" && arg == "data"))) {
                        send(probeError)
                        continue
                    }
                    if (rejectProbes && verb == "CWD") {
                        send("450 Busy")
                        continue
                    }
                    when (verb) {
                        "USER" -> send("331 Password required")
                        "PASS" -> send("230 Logged in")
                        "TYPE" -> send("200 Type set to $arg")
                        "CWD" -> {
                            val normalized = resolvePath(currentDir, arg)
                            if (normalized == "/" || normalized in existingDirs) {
                                currentDir = normalized
                                send("250 Directory changed")
                            } else {
                                send("550 Directory not found")
                            }
                        }
                        "MKD" -> {
                            val normalized = resolvePath(currentDir, arg)
                            existingDirs += normalized
                            if (mkdAlwaysReturns550AndCreatesDir) {
                                send("550 File exists")
                            } else {
                                send("257 \"$normalized\" created")
                            }
                        }
                        "RMD" -> {
                            val normalized = resolvePath(currentDir, arg)
                            val hasFilesInside = storedFiles.keys.any { it.startsWith("$normalized/") }
                            val hasSubdirsInside = existingDirs.any { it != normalized && it.startsWith("$normalized/") }
                            if (normalized !in existingDirs) {
                                send("550 Directory not found")
                            } else if (hasFilesInside || hasSubdirsInside) {
                                send("550 Directory not empty")
                            } else {
                                existingDirs.remove(normalized)
                                send("250 Directory removed")
                            }
                        }
                        "EPSV" -> {
                            if (!supportEpsv) {
                                send("$epsvReplyCode Command not implemented")
                            } else {
                                closePassiveResources()
                                val created = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).also {
                                    activeSockets += it
                                }
                                dataServer = created
                                send("229 Entering Extended Passive Mode (|||${created.localPort}|)")
                            }
                        }
                        "PASV" -> {
                            closePassiveResources()
                            val created = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).also {
                                activeSockets += it
                            }
                            dataServer = created
                            val p = created.localPort
                            val p1 = (p shr 8) and 0xFF
                            val p2 = p and 0xFF
                            val hostPart = overridePasvHost ?: "127,0,0,1"
                            send("227 Entering Passive Mode ($hostPart,$p1,$p2)")
                            if (blockAcceptInPasv && overridePasvHost == null) {
                                // Replica fielmente ftp.h:858 (webMAN MOD bloqueia em accept() dentro de PASV).
                                created.soTimeout = 3_000
                                acceptedDataSocket = created.accept().also { activeSockets += it }
                                pasvBlockingAcceptCount.incrementAndGet()
                            }
                        }
                        "SIZE" -> {
                            val key = resolvePath(currentDir, arg)
                            val fileOnlyName = key.substringAfterLast('/')
                            if (corruptReportedSizeForFile != null && fileOnlyName == corruptReportedSizeForFile && storedFiles.containsKey(key)) {
                                send("213 999999")
                            } else {
                                send(storedFiles[key]?.let { "213 ${it.size}" } ?: "550 Missing")
                            }
                        }
                        "MFMT" -> {
                            val spaceIdx = arg.indexOf(' ')
                            if (spaceIdx != 14) {
                                send("501 Syntax error")
                            } else {
                                val stamp = arg.substring(0, 14)
                                val targetFile = arg.substring(15)
                                val key = resolvePath(currentDir, targetFile)
                                if (storedFiles.containsKey(key)) {
                                    modifiedTimestamps[key] = stamp
                                    send("213 Modify=$stamp; $targetFile")
                                } else {
                                    send("550 File unavailable")
                                }
                            }
                        }
                        "RNFR" -> {
                            val candidate = resolvePath(currentDir, arg)
                            if (pauseAfterBackup != null && arg.startsWith(".cdk_tmp_") &&
                                storedFiles.keys.any { it.contains(".cdk_bak_") }
                            ) {
                                pauseAfterBackup.countDown()
                                reader.readLine()
                                return
                            }
                            if (storedFiles.containsKey(candidate) || candidate in existingDirs) {
                                renameFrom = candidate
                                send("350 Ready")
                            } else {
                                renameFrom = ""
                                send("550 RNFR Error")
                            }
                        }
                        "RNTO" -> {
                            if (renameFrom.startsWith("/dev_hdd0/tmp/cdk_stg_")) {
                                if (disconnectOnPromotion) return
                                if (stallOnPromotion) {
                                    reader.readLine()
                                    return
                                }
                            }
                            val destKey = resolvePath(currentDir, arg)
                            val sourceName = renameFrom.substringAfterLast('/')
                            if (failTmpRntoAfterBackup && sourceName.startsWith(".cdk_tmp_") && arg == "game.iso" && storedFiles.keys.any { it.contains(".cdk_bak_") }) {
                                send("550 Rename failed")
                            } else if (failPromoteStagingToTarget && renameFrom.startsWith("/dev_hdd0/tmp/cdk_stg_")) {
                                send("550 Simulated promotion failure")
                            } else if (refuseRntoOverExisting && (storedFiles.containsKey(destKey) || destKey in existingDirs)) {
                                send("550 File exists")
                            } else if (storedFiles.containsKey(renameFrom)) {
                                storedFiles[destKey] = requireNotNull(storedFiles.remove(renameFrom))
                                modifiedTimestamps.remove(renameFrom)?.let { modifiedTimestamps[destKey] = it }
                                if (arg.startsWith(".cdk_bak_")) {
                                    if (dropBackupReply) return
                                }
                                send("250 Renamed")
                            } else if (renameFrom in existingDirs) {
                                val prefix = "$renameFrom/"
                                val movedDirs = existingDirs.filter { it == renameFrom || it.startsWith(prefix) }
                                existingDirs.removeAll(movedDirs.toSet())
                                for (d in movedDirs) {
                                    existingDirs += if (d == renameFrom) destKey else destKey + d.removePrefix(renameFrom)
                                }
                                val movedFiles = storedFiles.keys.filter { it.startsWith(prefix) }
                                for (f in movedFiles) {
                                    val newPath = destKey + f.removePrefix(renameFrom)
                                    storedFiles[newPath] = requireNotNull(storedFiles.remove(f))
                                    modifiedTimestamps.remove(f)?.let { modifiedTimestamps[newPath] = it }
                                }
                                if (dropBackupReply && arg.startsWith("/dev_hdd0/tmp/cdk_bak_")) return
                                send("250 Directory renamed")
                            } else {
                                send("550 Source missing")
                            }
                            renameFrom = ""
                        }
                        "DELE" -> {
                            storedFiles.remove(resolvePath(currentDir, arg))
                            send("250 Deleted")
                        }
                        "MLSD", "LIST" -> {
                            if (verb == "MLSD" && !supportMlsd) {
                                closePassiveResources()
                                send("502 MLSD not implemented")
                            } else {
                                val data = acquireDataConnection()
                                if (data == null) {
                                    send("425 Use PASV first")
                                } else {
                                    val targetDir = if (arg.isBlank()) currentDir else resolvePath(currentDir, arg)
                                    if (targetDir != "/" && targetDir !in existingDirs) {
                                        closePassiveResources()
                                        send("550 Directory unavailable")
                                    } else {
                                        send("150 Opening ASCII listing")
                                        val prefix = if (targetDir == "/") "/" else "$targetDir/"
                                        val childDirs = existingDirs
                                            .filter { it != targetDir && it.startsWith(prefix) }
                                            .map { it.removePrefix(prefix).substringBefore('/') }
                                            .filter { it.isNotEmpty() }
                                            .toSortedSet()
                                        val childFiles = storedFiles.entries
                                            .filter { (k, _) ->
                                                k.startsWith(prefix) && '/' !in k.removePrefix(prefix)
                                            }
                                            .sortedBy { it.key }

                                        data.use { conn ->
                                            val out = BufferedWriter(OutputStreamWriter(conn.getOutputStream(), Charsets.UTF_8))
                                            if (verb == "MLSD") {
                                                val overrideMlsdLines = customMlsdLines
                                                if (overrideMlsdLines != null) {
                                                    for (line in overrideMlsdLines) {
                                                        out.write("$line\r\n")
                                                    }
                                                } else {
                                                    out.write("type=cdir;sizd=0;modify=20261219141800;UNIX.mode=0777;UNIX.uid=root;UNIX.gid=root; .\r\n")
                                                    out.write("type=pdir;sizd=0;modify=20261219141800;UNIX.mode=0777;UNIX.uid=root;UNIX.gid=root; ..\r\n")
                                                    for (d in childDirs) {
                                                        out.write("type=dir;sizd=0;modify=20261219141800;UNIX.mode=0777;UNIX.uid=root;UNIX.gid=root; $d\r\n")
                                                    }
                                                    for ((k, bytes) in childFiles) {
                                                        val fname = k.removePrefix(prefix)
                                                        val stamp = modifiedTimestamps[k] ?: "20261219141800"
                                                        out.write("type=file;size=${bytes.size};modify=$stamp;UNIX.mode=0666;UNIX.uid=root;UNIX.gid=root; $fname\r\n")
                                                    }
                                                }
                                            } else {
                                                val overrideLines = customListLines
                                                if (overrideLines != null) {
                                                    for (line in overrideLines) {
                                                        out.write("$line\r\n")
                                                    }
                                                } else {
                                                    out.write("drwxrwxrwx 1 root  root              0 Dec 19 14:18 .\r\n")
                                                    out.write("drwxrwxrwx 1 root  root              0 Dec 19 14:18 ..\r\n")
                                                    for (d in childDirs) {
                                                        out.write("drwxrwxrwx 1 root  root              0 Dec 19 14:18 $d\r\n")
                                                    }
                                                    for ((k, bytes) in childFiles) {
                                                        val fname = k.removePrefix(prefix)
                                                        out.write("-rw-rw-rw- 1 root  root  %13d Dec 19 14:18 %s\r\n".format(bytes.size, fname))
                                                    }
                                                }
                                            }
                                            out.flush()
                                        }
                                        closePassiveResources()
                                        send("226 [$targetDir] [OK]")
                                    }
                                }
                            }
                        }
                        "RETR" -> {
                            val data = acquireDataConnection()
                            if (data == null) {
                                send("425 Use PASV first")
                            } else {
                                val key = resolvePath(currentDir, arg)
                                val bytes = storedFiles[key]
                                if (bytes == null) {
                                    runCatching { data.close() }
                                    closePassiveResources()
                                    send("550 File Error \"$key\"")
                                } else {
                                    send("150 OK")
                                    data.use { conn ->
                                        conn.getOutputStream().write(bytes)
                                        conn.getOutputStream().flush()
                                    }
                                    closePassiveResources()
                                    send("226 OK")
                                }
                            }
                        }
                        "STOR" -> {
                            if (stallOnStor) {
                                onStorReached?.invoke()
                                // Block reading control line until client closes the socket.
                                while (!closed.get()) {
                                    if (reader.readLine() == null) break
                                }
                                break
                            }
                            val data = acquireDataConnection()
                            if (data == null) {
                                send("425 Use PASV first")
                            } else {
                                send("150 Opening binary data connection")
                                val bytes = ByteArrayOutputStream()
                                data.use { conn ->
                                    conn.getInputStream().copyTo(bytes)
                                }
                                closePassiveResources()
                                val key = resolvePath(currentDir, arg)
                                val payload = bytes.toByteArray()
                                if (
                                    simulateWebmanUnlockSavedata &&
                                    key.startsWith("/dev_hdd0/home/") &&
                                    key.endsWith("/PARAM.SFO") &&
                                    payload.size in 16 until 4096
                                ) {
                                    // Simula ftp.h:504 -> unlock_param_sfo zerando campos dentro de /dev_hdd0/home/.
                                    for (i in (payload.size - 16) until payload.size) {
                                        payload[i] = 0
                                    }
                                }
                                storedFiles[key] = payload
                                send("226 Transfer complete")
                            }
                        }
                        "QUIT" -> {
                            send("221 Goodbye")
                            break
                        }
                        else -> send("502 Unknown command")
                    }
                }
            } catch (_: Exception) {
                // Socket closed by client or test teardown.
            } finally {
                closePassiveResources()
                runCatching { socket.close() }
                onClientDisconnected?.invoke()
            }
        }

        private fun resolvePath(currentDir: String, arg: String): String {
            val trimmed = arg.trim()
            return if (trimmed.startsWith('/')) {
                normalizePath(trimmed)
            } else if (currentDir == "/") {
                normalizePath("/$trimmed")
            } else {
                normalizePath("$currentDir/$trimmed")
            }
        }

        private fun normalizePath(path: String): String {
            val parts = path.trim().split('/').filter { it.isNotEmpty() }
            return if (parts.isEmpty()) "/" else "/" + parts.joinToString("/")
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
